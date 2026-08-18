#pragma once

#include <QObject>
#include <QTcpSocket>
#include <QTimer>
#include <QByteArray>
#include <cstdint>

// TCP client that sends video/audio data using BetterCast wire protocol.
// Format: [4B BE length][1B type (0x01=video, 0x02=audio)][payload]
class NetworkSender : public QObject {
    Q_OBJECT
public:
    explicit NetworkSender(QObject* parent = nullptr);
    ~NetworkSender() override;

    void connectTo(const QString& host, uint16_t port);
    void disconnect();
    bool isConnected() const;

    // The controller checks this *before encoding* so no already-encoded HEVC
    // reference frame is dropped merely because TCP is congested.
    bool canAcceptVideo() const;
    qint64 pendingWriteBytes() const;

    void sendVideo(const QByteArray& payload);
    void sendAudio(const QByteArray& payload);

signals:
    void connected();
    void disconnected();
    void error(const QString& message);
    void connectionFailed(const QString& message);
    void keyframeRequested();

private:
    void sendPacket(uint8_t type, const QByteArray& payload);
    void attemptConnect();
    void processIncomingData();

    QTcpSocket* m_socket = nullptr;
    QString m_host;
    uint16_t m_port = 0;
    int m_retryCount = 0;
    static constexpr int MaxRetries = 4;
    static constexpr qint64 MaxPendingVideoBytes = 8 * 1024 * 1024;
    static constexpr int MaxIncomingPacketBytes = 100 * 1024;
    static constexpr int MaxIncomingBufferedBytes = 256 * 1024;
    QTimer m_retryTimer;
    QByteArray m_incomingBuffer;
    bool m_hasConnected = false;
    qint64 m_lastInputEventId = -1;
};
