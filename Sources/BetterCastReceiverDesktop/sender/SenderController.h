#pragma once

#include <QObject>
#include <QByteArray>
#include <QString>
#include <cstdint>

class ScreenCapture;
class VideoEncoderFF;
class NetworkSender;
class VirtualDisplayVDD;
class QThread;

// Orchestrates screen capture → encode → send pipeline.
// Manages lifecycle and wiring between components.
// Optionally creates a virtual display via VDD before streaming.
class SenderController : public QObject {
    Q_OBJECT
public:
    explicit SenderController(QObject* parent = nullptr);
    ~SenderController() override;

    // Start sender mode: capture screen, encode, and stream to receiver
    bool startSending(const QString& receiverHost, uint16_t port = 51820,
                      int fps = 30, int bitrateMbps = 8);
    void stopSending();
    bool isSending() const { return m_sending; }

    // Monitor selection (adapter + output index from DXGI enumeration)
    void setMonitorIndex(int adapterIndex, int outputIndex);
    void setScreenIndex(int screenIndex) { m_screenIndex = screenIndex; }
    void setDisplayName(const QString& name) { m_displayName = name; }

    // VDD virtual display management
    VirtualDisplayVDD* vdd() const { return m_vdd; }

    QString encoderInfo() const;

signals:
    void started();
    void stopped();
    void connected();
    void disconnected();
    void error(const QString& message);
    void statusChanged(const QString& status);

private slots:
    void onFrameCaptured(const QByteArray& nv12, int width, int height);
    void onEncoded(const QByteArray& payload);
    void onConnected();
    void onDisconnected();
    void onEncodingFinished(bool success);
    void onEncoderInitialized(bool success, const QString& encoderName);

private:
    void stopSoon();

    ScreenCapture* m_capture = nullptr;
    VideoEncoderFF* m_encoder = nullptr;
    QThread* m_encoderThread = nullptr;
    NetworkSender* m_network = nullptr;
    VirtualDisplayVDD* m_vdd = nullptr;
    bool m_sending = false;
    bool m_encoderReady = false;
    bool m_encoderInitializing = false;
    bool m_encodePending = false;
    int m_fps = 30;
    int m_bitrateMbps = 8;
    int m_adapterIndex = 0;
    int m_outputIndex = 0;
    int m_screenIndex = 0;
    QString m_displayName;
    QString m_encoderDisplayName;
    QByteArray m_initialNv12;
    int m_initialWidth = 0;
    int m_initialHeight = 0;
    bool m_congested = false;
    bool m_stopQueued = false;
    quint64 m_lifecycle = 0;
};
