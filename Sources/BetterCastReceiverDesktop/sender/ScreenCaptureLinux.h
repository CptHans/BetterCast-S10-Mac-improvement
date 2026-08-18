#pragma once

// This file is compiled only for the Linux ENABLE_SENDER build.  Qt Multimedia
// uses the desktop's xdg-desktop-portal/PipeWire backend on Wayland.

#include "ScreenCapture.h"

#include <QElapsedTimer>
#include <QString>
#include <QThread>
#include <QVideoFrame>

#include <atomic>

class QMediaCaptureSession;
class QScreenCapture;
class QVideoSink;

class ScreenCaptureLinux final : public ScreenCapture {
    Q_OBJECT
public:
    explicit ScreenCaptureLinux(int targetFps = 30, QObject* parent = nullptr);
    ~ScreenCaptureLinux() override;

    // QScreen indices are refreshed by the sender UI.  Wayland compositors may
    // still require the portal chooser to make the final selection.
    void setScreenIndex(int index) { m_screenIndex = index; }
    void setScreenName(const QString& name) { m_screenName = name; }

    bool start() override;
    void stop() override;
    bool isRunning() const override { return m_running; }
    QSize resolution() const override { return m_resolution; }

private slots:
    void onVideoFrameChanged(const QVideoFrame& frame);

private:
    void reportCaptureProblem(const QString& message);
    void handleCaptureError(const QString& backendMessage);

    QMediaCaptureSession* m_session = nullptr;
    QScreenCapture* m_capture = nullptr;
    QVideoSink* m_videoSink = nullptr;

    // Mapping/copying and RGB -> NV12 conversion run here, never in the GUI
    // callback that receives frames from Qt Multimedia.
    QThread m_frameWorkerThread;
    QObject* m_frameWorker = nullptr;
    std::atomic_bool m_frameProcessing{false};
    std::atomic<quint64> m_generation{0};

    int m_targetFps = 30;
    int m_screenIndex = 0;
    QString m_screenName;
    QSize m_resolution;
    QElapsedTimer m_clock;
    qint64 m_lastDeliveredNs = -1;
    QString m_lastProblem;
    bool m_running = false;
    bool m_seenActive = false;
};
