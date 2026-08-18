#include "SenderController.h"
#include "VideoEncoderFF.h"
#include "NetworkSender.h"
#include <QDebug>
#include <QMetaObject>
#include <QThread>
#include <QTimer>

#include <utility>

#ifdef _WIN32
#include "VirtualDisplayVDD.h"
#include "ScreenCaptureWin.h"
#endif
#ifdef __linux__
#include "ScreenCaptureLinux.h"
#endif

SenderController::SenderController(QObject* parent)
    : QObject(parent)
{
#ifdef _WIN32
    m_vdd = new VirtualDisplayVDD(this);
    connect(m_vdd, &VirtualDisplayVDD::statusChanged,
            this, &SenderController::statusChanged);
    connect(m_vdd, &VirtualDisplayVDD::error,
            this, &SenderController::error);
#endif
}

void SenderController::setMonitorIndex(int adapterIndex, int outputIndex) {
    m_adapterIndex = adapterIndex;
    m_outputIndex = outputIndex;
}

SenderController::~SenderController() {
    stopSending();
}

bool SenderController::startSending(const QString& receiverHost, uint16_t port,
                                     int fps, int bitrateMbps) {
    if (m_sending) {
        qWarning() << "Sender: Already sending";
        return false;
    }

    m_fps = fps;
    m_bitrateMbps = bitrateMbps;

    // Create screen capture (targeting selected monitor)
#ifdef _WIN32
    auto* cap = new ScreenCaptureWin(fps, this);
    cap->setMonitorIndex(m_adapterIndex, m_outputIndex);
    cap->setDisplayName(m_displayName);
    m_capture = cap;
#elif defined(__linux__)
    auto* cap = new ScreenCaptureLinux(fps, this);
    cap->setScreenIndex(m_screenIndex);
    cap->setScreenName(m_displayName);
    m_capture = cap;
#else
    emit error("Screen capture not yet supported on this platform");
    emit statusChanged("Sender not available on this platform yet");
    return false;
#endif

#ifdef __linux__
    // The optimized Android receiver accepts video/hevc and cannot use a
    // fallback H.264 stream.
    m_encoder = new VideoEncoderFF(VideoEncoderFF::Codec::HEVC);
    m_encoderThread = new QThread(this);
    m_encoderThread->setObjectName("BetterCastHevcEncoder");
    m_encoder->moveToThread(m_encoderThread);
    m_encoderThread->start();
#else
    m_encoder = new VideoEncoderFF(VideoEncoderFF::Codec::H264, this);
#endif
    m_network = new NetworkSender(this);

    // Wire signals
    connect(m_capture, &ScreenCapture::frameCaptured,
            this, &SenderController::onFrameCaptured);
    connect(m_capture, &ScreenCapture::error, this, [this](const QString& message) {
        emit error(message);
        stopSoon();
    });

    connect(m_encoder, &VideoEncoderFF::encoded,
            this, &SenderController::onEncoded);
    connect(m_encoder, &VideoEncoderFF::error,
            this, &SenderController::error);
#ifdef __linux__
    connect(m_encoder, &VideoEncoderFF::encodingFinished,
            this, &SenderController::onEncodingFinished);
    connect(m_encoder, &VideoEncoderFF::encoderInitialized,
            this, &SenderController::onEncoderInitialized);
#endif

    connect(m_network, &NetworkSender::connected,
            this, &SenderController::onConnected);
    connect(m_network, &NetworkSender::disconnected,
            this, &SenderController::onDisconnected);
    connect(m_network, &NetworkSender::error,
            this, &SenderController::error);
    connect(m_network, &NetworkSender::connectionFailed, this, [this](const QString& message) {
        emit statusChanged("Connection failed: " + message);
        stopSoon();
    });
    connect(m_network, &NetworkSender::keyframeRequested,
            m_encoder, &VideoEncoderFF::requestKeyframe);

    // Connect to receiver first
    m_sending = true;
    m_encoderReady = false;
    m_encoderInitializing = false;
    m_encodePending = false;
    m_encoderDisplayName.clear();
    m_initialNv12.clear();
    m_initialWidth = 0;
    m_initialHeight = 0;
    m_congested = false;
    ++m_lifecycle;
    m_stopQueued = false;
    emit statusChanged("Connecting to receiver...");
    m_network->connectTo(receiverHost, port);
    return true;
}

void SenderController::stopSending() {
    const bool wasSending = m_sending;
    if (!wasSending && !m_capture && !m_encoder && !m_network) return;

    m_sending = false;
    m_encoderReady = false;
    m_encoderInitializing = false;
    m_encodePending = false;
    m_encoderDisplayName.clear();
    m_initialNv12.clear();
    m_initialWidth = 0;
    m_initialHeight = 0;
    m_congested = false;
    ++m_lifecycle;
    m_stopQueued = false;

    if (m_capture) {
        m_capture->stop();
        delete m_capture;
        m_capture = nullptr;
    }
    if (m_encoder) {
#ifdef __linux__
        if (m_encoderThread && m_encoderThread->isRunning()) {
            VideoEncoderFF* encoder = m_encoder;
            QMetaObject::invokeMethod(encoder, [encoder]() { encoder->shutdown(); },
                                      Qt::BlockingQueuedConnection);
            connect(m_encoderThread, &QThread::finished, encoder, &QObject::deleteLater);
            m_encoderThread->quit();
            m_encoderThread->wait();
        } else {
            delete m_encoder;
        }
        m_encoder = nullptr;
        delete m_encoderThread;
        m_encoderThread = nullptr;
#else
        m_encoder->shutdown();
        delete m_encoder;
        m_encoder = nullptr;
#endif
    }
    if (m_network) {
        m_network->disconnect();
        delete m_network;
        m_network = nullptr;
    }

    if (wasSending) {
        emit stopped();
    }
}

void SenderController::onConnected() {
    qDebug() << "Sender: Connected to receiver, starting capture...";
    emit connected();
#ifdef __linux__
    emit statusChanged("Connected — choose the permitted display in the Wayland portal...");
#else
    emit statusChanged("Connected — starting screen capture...");
#endif

    if (m_capture && !m_capture->isRunning()) {
        if (!m_capture->start()) {
            emit error("Failed to start screen capture");
            stopSoon();
        }
    }
}

void SenderController::onDisconnected() {
    qDebug() << "Sender: Disconnected from receiver";
    emit disconnected();
    if (m_sending) {
        emit statusChanged("Receiver disconnected");
        stopSoon();
    }
}

void SenderController::onFrameCaptured(const QByteArray& nv12, int width, int height) {
    if (!m_encoder || !m_network || !m_sending) return;

    // Do this before encoding, never after: dropping an encoded HEVC frame
    // would break the decoder's reference chain. The next encoded source frame
    // naturally references the last frame that was actually sent.
    if (!m_network->canAcceptVideo()) {
        if (!m_congested) {
            m_congested = true;
            emit statusChanged(QString("TCP backlog is %1 MiB; pausing source frames until receiver catches up")
                                   .arg(m_network->pendingWriteBytes() / (1024.0 * 1024.0), 0, 'f', 1));
        }
        return;
    }
    if (m_congested) {
        m_congested = false;
        emit statusChanged("TCP backlog cleared — resuming screen stream");
    }

    // Lazy-init encoder on first frame (captures real resolution)
    if (!m_encoderReady) {
#ifdef __linux__
        if (m_encoderInitializing) {
            return;
        }
        m_encoderInitializing = true;
        m_initialNv12 = nv12;
        m_initialWidth = width;
        m_initialHeight = height;
        VideoEncoderFF* encoder = m_encoder;
        const int fps = m_fps;
        const int bitrateMbps = m_bitrateMbps;
        const bool invoked = QMetaObject::invokeMethod(encoder,
            [encoder, width, height, fps, bitrateMbps]() {
                encoder->initializeAsync(width, height, fps, bitrateMbps);
            }, Qt::QueuedConnection);
        if (!invoked) {
            m_encoderInitializing = false;
            m_initialNv12.clear();
            emit error("Could not queue HEVC encoder initialization");
            stopSoon();
        }
        return;
#else
        if (!m_encoder->init(width, height, m_fps, m_bitrateMbps)) {
            emit error(QString("Failed to initialize %1 encoder").arg(m_encoder->codecName()));
            stopSoon();
            return;
        }
        m_encoderReady = true;
        m_encoderDisplayName = m_encoder->encoderName();
        emit statusChanged(QString("Streaming %1x%2 via %3")
                               .arg(width).arg(height).arg(m_encoderDisplayName));
        // Force first frame to be a keyframe
        m_encoder->requestKeyframe();
#endif
    }

#ifdef __linux__
    if (m_encodePending) {
        return;
    }
    m_encodePending = true;
    VideoEncoderFF* encoder = m_encoder;
    const bool queued = QMetaObject::invokeMethod(encoder,
        [encoder, nv12, width, height]() { encoder->encode(nv12, width, height); },
        Qt::QueuedConnection);
    if (!queued) {
        m_encodePending = false;
        emit error("Could not queue a captured frame to the HEVC encoder");
        stopSoon();
    }
#else
    if (!m_encoder->encode(nv12, width, height)) {
        stopSoon();
    }
#endif
}

void SenderController::onEncoded(const QByteArray& payload) {
    if (m_network && m_network->isConnected()) {
        m_network->sendVideo(payload);
    }
}

void SenderController::onEncodingFinished(bool success) {
#ifdef __linux__
    m_encodePending = false;
    if (!success && m_sending) {
        stopSoon();
    }
#else
    Q_UNUSED(success);
#endif
}

void SenderController::onEncoderInitialized(bool success, const QString& encoderName) {
#ifdef __linux__
    m_encoderInitializing = false;
    if (!m_sending) {
        m_initialNv12.clear();
        return;
    }
    if (!success) {
        m_initialNv12.clear();
        emit error("Failed to initialize HEVC encoder");
        stopSoon();
        return;
    }

    m_encoderReady = true;
    m_encoderDisplayName = encoderName;
    emit statusChanged(QString("Streaming %1x%2 via %3")
                           .arg(m_initialWidth).arg(m_initialHeight).arg(m_encoderDisplayName));

    QByteArray firstFrame = std::move(m_initialNv12);
    const int width = m_initialWidth;
    const int height = m_initialHeight;
    m_initialWidth = 0;
    m_initialHeight = 0;
    if (firstFrame.isEmpty()) {
        return;
    }
    if (!m_network || !m_network->canAcceptVideo()) {
        // This is still raw source data, so skipping it cannot break HEVC
        // references. The next capture callback will encode normally.
        return;
    }

    m_encodePending = true;
    VideoEncoderFF* encoder = m_encoder;
    const bool queued = QMetaObject::invokeMethod(encoder,
        [encoder, firstFrame, width, height]() { encoder->encode(firstFrame, width, height); },
        Qt::QueuedConnection);
    if (!queued) {
        m_encodePending = false;
        emit error("Could not queue the first frame to the HEVC encoder");
        stopSoon();
    }
#else
    Q_UNUSED(success);
    Q_UNUSED(encoderName);
#endif
}

QString SenderController::encoderInfo() const {
    if (m_encoder) {
        if (!m_encoderDisplayName.isEmpty()) {
            return m_encoderDisplayName;
        }
#ifdef __linux__
        return "HEVC NVENC (selecting encoder)";
#else
        return m_encoder->codecName() + " (selecting encoder)";
#endif
    }
    return "Not initialized";
}

void SenderController::stopSoon() {
    if (m_stopQueued || !m_sending) {
        return;
    }
    m_stopQueued = true;
    const quint64 lifecycle = m_lifecycle;
    QTimer::singleShot(0, this, [this, lifecycle]() {
        if (m_lifecycle != lifecycle) {
            return;
        }
        m_stopQueued = false;
        stopSending();
    });
}
