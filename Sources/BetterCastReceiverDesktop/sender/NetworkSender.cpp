#include "NetworkSender.h"
#include "../MainWindow.h"  // for LogManager
#include <QDebug>
#include <QJsonDocument>
#include <QJsonObject>
#include <QtEndian>

NetworkSender::NetworkSender(QObject* parent)
    : QObject(parent)
    , m_socket(new QTcpSocket(this))
{
    m_socket->setSocketOption(QAbstractSocket::LowDelayOption, 1);
    m_socket->setSocketOption(QAbstractSocket::KeepAliveOption, 1);
    m_socket->setReadBufferSize(MaxIncomingBufferedBytes);
    m_retryTimer.setSingleShot(true);
    connect(&m_retryTimer, &QTimer::timeout, this, &NetworkSender::attemptConnect);

    connect(m_socket, &QTcpSocket::connected, this, [this]() {
        m_retryCount = 0;
        m_hasConnected = true;
        LogManager::instance().log("Sender: TCP connected to receiver");
        emit connected();
    });

    connect(m_socket, &QTcpSocket::disconnected, this, [this]() {
        qDebug() << "Sender: TCP disconnected";
        emit disconnected();
    });

    connect(m_socket, &QTcpSocket::errorOccurred, this, [this](QAbstractSocket::SocketError err) {
        if (err == QAbstractSocket::ConnectionRefusedError && m_retryCount < MaxRetries) {
            m_retryCount++;
            int delayMs = m_retryCount * 1000;  // 1s, 2s, 3s, 4s
            LogManager::instance().log(QString("Sender: Connection refused, retry %1/%2 in %3s...")
                .arg(m_retryCount).arg(MaxRetries).arg(delayMs / 1000));
            m_retryTimer.start(delayMs);
            return;
        }
        QString errMsg = m_socket->errorString();
        if (err == QAbstractSocket::ConnectionRefusedError) {
            errMsg += QString("\nThe receiver at %1:%2 is not accepting connections. "
                              "Check that:\n"
                              "  1. Receiver mode is started on the target device\n"
                              "  2. The receiver's firewall allows incoming TCP on this port\n"
                              "  3. The discovered port matches the receiver's actual listening port")
                          .arg(m_host).arg(m_port);
        }
        qWarning() << "Sender: TCP error:" << errMsg;
        LogManager::instance().log(QString("Sender error: %1").arg(errMsg));
        emit error(errMsg);
        if (!m_hasConnected) {
            emit connectionFailed(errMsg);
        }
    });

    connect(m_socket, &QTcpSocket::readyRead, this, &NetworkSender::processIncomingData);
}

NetworkSender::~NetworkSender() {
    disconnect();
}

void NetworkSender::connectTo(const QString& host, uint16_t port) {
    m_host = host;
    m_port = port;
    m_retryCount = 0;
    m_hasConnected = false;
    m_incomingBuffer.clear();
    m_lastInputEventId = -1;
    attemptConnect();
}

void NetworkSender::attemptConnect() {
    if (m_socket->state() != QAbstractSocket::UnconnectedState) {
        m_socket->abort();
    }
    LogManager::instance().log(QString("Sender: Connecting to %1:%2").arg(m_host).arg(m_port));
    m_socket->connectToHost(m_host, m_port);
}

void NetworkSender::disconnect() {
    m_retryTimer.stop();
    m_retryCount = MaxRetries;  // prevent further retries
    m_incomingBuffer.clear();
    if (m_socket->state() != QAbstractSocket::UnconnectedState) {
        m_socket->abort();
    }
}

bool NetworkSender::isConnected() const {
    return m_socket->state() == QAbstractSocket::ConnectedState;
}

bool NetworkSender::canAcceptVideo() const {
    return isConnected() && m_socket->bytesToWrite() < MaxPendingVideoBytes;
}

qint64 NetworkSender::pendingWriteBytes() const {
    return m_socket->bytesToWrite();
}

void NetworkSender::sendPacket(uint8_t type, const QByteArray& payload) {
    if (!isConnected()) return;

    // BetterCast TCP framing: [4B BE length][1B type][payload]
    // length = 1 (type byte) + payload size
    // QByteArray is int-sized, so a valid non-negative QByteArray payload is
    // always representable in the protocol's uint32 length field.
    uint32_t totalLen = 1 + static_cast<uint32_t>(payload.size());
    uint32_t lenBE = qToBigEndian(totalLen);

    QByteArray packet;
    packet.reserve(5 + payload.size());
    packet.append(reinterpret_cast<const char*>(&lenBE), 4);
    packet.append(reinterpret_cast<const char*>(&type), 1);
    packet.append(payload);
    if (m_socket->write(packet) != packet.size()) {
        emit error("Sender TCP write could not queue a complete packet");
    }
}

void NetworkSender::sendVideo(const QByteArray& payload) {
    sendPacket(0x01, payload);
}

void NetworkSender::sendAudio(const QByteArray& payload) {
    sendPacket(0x02, payload);
}

void NetworkSender::processIncomingData() {
    m_incomingBuffer.append(m_socket->readAll());
    if (m_incomingBuffer.size() > MaxIncomingBufferedBytes) {
        const QString message = "Receiver-to-sender input buffer exceeded its safety limit; closing connection";
        qWarning() << "Sender:" << message;
        emit error(message);
        m_socket->abort();
        m_incomingBuffer.clear();
        return;
    }

    int consumed = 0;
    while (m_incomingBuffer.size() - consumed >= 4) {
        const auto* lengthData = reinterpret_cast<const uint8_t*>(m_incomingBuffer.constData() + consumed);
        const uint32_t length = qFromBigEndian<uint32_t>(lengthData);
        if (length == 0 || length > MaxIncomingPacketBytes) {
            const QString message = QString("Invalid receiver input packet length %1; closing connection").arg(length);
            qWarning() << "Sender:" << message;
            emit error(message);
            m_socket->abort();
            m_incomingBuffer.clear();
            return;
        }
        const qint64 total = 4 + static_cast<qint64>(length);
        if (m_incomingBuffer.size() - consumed < total) {
            break;
        }

        const QByteArray json = m_incomingBuffer.mid(consumed + 4, static_cast<int>(length));
        consumed += static_cast<int>(total);
        QJsonParseError parseError;
        const QJsonDocument document = QJsonDocument::fromJson(json, &parseError);
        if (!document.isObject()) {
            qDebug() << "Sender: ignoring malformed receiver input packet:" << parseError.errorString();
            continue;
        }

        const QJsonObject event = document.object();
        const qint64 eventId = event.value("eventId").toVariant().toLongLong();
        if (eventId > 0 && eventId == m_lastInputEventId) {
            continue;
        }
        if (eventId > 0) {
            m_lastInputEventId = eventId;
        }
        if (event.value("type").toInt(-1) == 99 && event.value("keyCode").toInt(-1) == 999) {
            LogManager::instance().log("Sender: receiver requested an HEVC keyframe");
            emit keyframeRequested();
        }
        // Heartbeats and other input events are intentionally drained but not
        // injected on Linux in this sender version.
    }
    if (consumed > 0) {
        m_incomingBuffer.remove(0, consumed);
    }
}
