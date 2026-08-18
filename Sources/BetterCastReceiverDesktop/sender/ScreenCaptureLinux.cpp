#include "ScreenCaptureLinux.h"

#include "../MainWindow.h"

#include <QGuiApplication>
#include <QImage>
#include <QMediaCaptureSession>
#include <QMetaObject>
#include <QPointer>
#include <QScreen>
#include <QScreenCapture>
#include <QVideoFrameFormat>
#include <QVideoSink>

#include <algorithm>
#include <cstring>
#include <memory>
#include <utility>

extern "C" {
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>
}

namespace {

struct ConvertedFrame {
    QByteArray nv12;
    QSize size;
    QString error;
    QString warning;
};

bool hasMappedRows(const QVideoFrame& frame, int plane, int rows, int rowBytes) {
    if (plane < 0 || plane >= frame.planeCount() || rows <= 0 || rowBytes <= 0) {
        return false;
    }

    const int stride = frame.bytesPerLine(plane);
    if (!frame.bits(plane) || stride < rowBytes) {
        return false;
    }

    const qint64 required = static_cast<qint64>(stride) * (rows - 1) + rowBytes;
    return frame.mappedBytes(plane) >= required;
}

void copyRows(uchar* destination, int destinationStride, const uchar* source, int sourceStride,
              int rowBytes, int rows) {
    for (int row = 0; row < rows; ++row) {
        std::memcpy(destination + row * destinationStride, source + row * sourceStride, rowBytes);
    }
}

bool convertWithSws(const uchar* source, int sourceStride, int sourceWidth, int sourceHeight,
                    AVPixelFormat sourceFormat, ConvertedFrame* result) {
    const int width = sourceWidth & ~1;
    const int height = sourceHeight & ~1;
    if (!source || sourceStride <= 0 || width < 2 || height < 2) {
        result->error = "invalid RGB frame dimensions or stride";
        return false;
    }

    using SwsContextPtr = std::unique_ptr<SwsContext, decltype(&sws_freeContext)>;
    thread_local SwsContextPtr sws(nullptr, &sws_freeContext);
    SwsContext* cached = sws_getCachedContext(sws.release(), width, height, sourceFormat,
                                              width, height, AV_PIX_FMT_NV12,
                                              SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
    sws.reset(cached);
    if (!cached) {
        result->error = "libswscale could not create an RGB-to-NV12 converter";
        return false;
    }

    QByteArray nv12(width * height * 3 / 2, Qt::Uninitialized);
    uint8_t* destinationData[4] = {
        reinterpret_cast<uint8_t*>(nv12.data()),
        reinterpret_cast<uint8_t*>(nv12.data()) + width * height,
        nullptr,
        nullptr,
    };
    int destinationStride[4] = {width, width, 0, 0};
    const uint8_t* sourceData[4] = {reinterpret_cast<const uint8_t*>(source), nullptr, nullptr, nullptr};
    int sourceStrides[4] = {sourceStride, 0, 0, 0};

    const int scaled = sws_scale(cached, sourceData, sourceStrides, 0, height,
                                 destinationData, destinationStride);
    if (scaled != height) {
        result->error = "libswscale failed while converting a captured frame to NV12";
        return false;
    }

    result->nv12 = std::move(nv12);
    result->size = QSize(width, height);
    return true;
}

AVPixelFormat pixelFormatFor(const QVideoFrameFormat::PixelFormat format) {
    switch (format) {
    case QVideoFrameFormat::Format_BGRA8888:
    case QVideoFrameFormat::Format_BGRA8888_Premultiplied:
        return AV_PIX_FMT_BGRA;
    case QVideoFrameFormat::Format_BGRX8888:
        return AV_PIX_FMT_BGR0;
    case QVideoFrameFormat::Format_RGBA8888:
        return AV_PIX_FMT_RGBA;
    case QVideoFrameFormat::Format_RGBX8888:
        return AV_PIX_FMT_RGB0;
    case QVideoFrameFormat::Format_ARGB8888:
    case QVideoFrameFormat::Format_ARGB8888_Premultiplied:
        return AV_PIX_FMT_ARGB;
    case QVideoFrameFormat::Format_XRGB8888:
        return AV_PIX_FMT_0RGB;
    case QVideoFrameFormat::Format_ABGR8888:
        return AV_PIX_FMT_ABGR;
    case QVideoFrameFormat::Format_XBGR8888:
        return AV_PIX_FMT_0BGR;
    default:
        return AV_PIX_FMT_NONE;
    }
}

ConvertedFrame convertFrame(QVideoFrame frame) {
    ConvertedFrame result;
    const int sourceWidth = frame.width();
    const int sourceHeight = frame.height();
    const int width = sourceWidth & ~1;
    const int height = sourceHeight & ~1;

    if (!frame.isValid() || sourceWidth <= 0 || sourceHeight <= 0) {
        result.error = "received an invalid or inactive screen frame";
        return result;
    }
    if (width < 2 || height < 2) {
        result.error = QString("captured dimensions %1x%2 cannot be represented as NV12")
                           .arg(sourceWidth).arg(sourceHeight);
        return result;
    }
    if (width != sourceWidth || height != sourceHeight) {
        result.warning = QString("cropping odd captured dimensions %1x%2 to NV12-safe %3x%4")
                             .arg(sourceWidth).arg(sourceHeight).arg(width).arg(height);
    }

    const auto format = frame.pixelFormat();
    if (frame.map(QVideoFrame::ReadOnly)) {
        if (format == QVideoFrameFormat::Format_NV12) {
            QByteArray nv12(width * height * 3 / 2, Qt::Uninitialized);
            auto* destinationY = reinterpret_cast<uchar*>(nv12.data());
            auto* destinationUv = destinationY + width * height;
            bool copied = false;

            if (frame.planeCount() >= 2 &&
                hasMappedRows(frame, 0, height, width) &&
                hasMappedRows(frame, 1, height / 2, width)) {
                copyRows(destinationY, width, frame.bits(0), frame.bytesPerLine(0), width, height);
                copyRows(destinationUv, width, frame.bits(1), frame.bytesPerLine(1), width, height / 2);
                copied = true;
            } else if (frame.planeCount() == 1 && frame.bits(0) &&
                       frame.bytesPerLine(0) >= width) {
                const int stride = frame.bytesPerLine(0);
                const qint64 required = static_cast<qint64>(stride) * height +
                    static_cast<qint64>(stride) * (height / 2 - 1) + width;
                if (frame.mappedBytes(0) >= required) {
                    copyRows(destinationY, width, frame.bits(0), stride, width, height);
                    copyRows(destinationUv, width, frame.bits(0) + stride * height, stride,
                             width, height / 2);
                    copied = true;
                }
            }

            frame.unmap();
            if (!copied) {
                result.error = "mapped NV12 frame has missing, short, or unsupported planes";
                return result;
            }
            result.nv12 = std::move(nv12);
            result.size = QSize(width, height);
            return result;
        }

        const AVPixelFormat sourceFormat = pixelFormatFor(format);
        if (sourceFormat != AV_PIX_FMT_NONE && hasMappedRows(frame, 0, height, width * 4)) {
            const bool converted = convertWithSws(frame.bits(0), frame.bytesPerLine(0),
                                                  sourceWidth, sourceHeight, sourceFormat, &result);
            frame.unmap();
            return result;
        }

        frame.unmap();
    }

    // Qt can convert some compositor-owned or uncommon image formats that are
    // not directly mappable.  Keep this as a safe, CPU-copy fallback rather
    // than assuming a plane layout we do not understand.
    QImage image = frame.toImage();
    if (image.isNull()) {
        result.error = QString("unsupported or non-mappable pixel format %1; Qt could not convert it to QImage")
                           .arg(static_cast<int>(format));
        return result;
    }
    image = image.convertToFormat(QImage::Format_RGBA8888);
    if (!convertWithSws(image.constBits(), image.bytesPerLine(), image.width(), image.height(),
                        AV_PIX_FMT_RGBA, &result)) {
        result.error.prepend("QImage fallback failed: ");
    }
    return result;
}

} // namespace

ScreenCaptureLinux::ScreenCaptureLinux(int targetFps, QObject* parent)
    : ScreenCapture(parent)
    , m_targetFps(std::clamp(targetFps, 15, 120))
    , m_videoSink(new QVideoSink(this))
    , m_frameWorker(new QObject())
{
    m_frameWorker->moveToThread(&m_frameWorkerThread);
    m_frameWorkerThread.setObjectName("BetterCastFrameCopy");
    m_frameWorkerThread.start();
    connect(m_videoSink, &QVideoSink::videoFrameChanged,
            this, &ScreenCaptureLinux::onVideoFrameChanged);
}

ScreenCaptureLinux::~ScreenCaptureLinux() {
    stop();
    if (m_frameWorker) {
        connect(&m_frameWorkerThread, &QThread::finished,
                m_frameWorker, &QObject::deleteLater);
        m_frameWorkerThread.quit();
        m_frameWorkerThread.wait();
        m_frameWorker = nullptr;
    }
}

bool ScreenCaptureLinux::start() {
    if (m_running) {
        return true;
    }

    const QList<QScreen*> screens = QGuiApplication::screens();
    if (screens.isEmpty()) {
        emit error("Linux screen capture cannot start: no active QScreen is available");
        return false;
    }

    int index = m_screenIndex;
    if (index < 0 || index >= screens.size()) {
        index = 0;
    }
    if (!m_screenName.isEmpty()) {
        for (int candidate = 0; candidate < screens.size(); ++candidate) {
            if (screens.at(candidate) && screens.at(candidate)->name() == m_screenName) {
                index = candidate;
                break;
            }
        }
    }
    QScreen* screen = screens.at(index);
    if (!screen || screen->geometry().isEmpty()) {
        emit error("Linux screen capture cannot start: the selected screen is inactive or unavailable");
        return false;
    }

    m_session = new QMediaCaptureSession(this);
    m_capture = new QScreenCapture(this);
    const bool isWayland = QGuiApplication::platformName().contains("wayland", Qt::CaseInsensitive);
    if (!isWayland) {
        m_capture->setScreen(screen);
    }
    m_session->setScreenCapture(m_capture);
    m_session->setVideoSink(m_videoSink);

    connect(m_capture, &QScreenCapture::errorOccurred, this,
            [this](QScreenCapture::Error, const QString& backendMessage) {
                handleCaptureError(backendMessage);
            });
    connect(m_capture, &QScreenCapture::activeChanged, this, [this](bool active) {
        if (active) {
            m_seenActive = true;
            LogManager::instance().log("Sender: Wayland/PipeWire screen capture is active");
        } else if (m_running && m_seenActive) {
            handleCaptureError("the portal or PipeWire capture session stopped");
        }
    });
    if (!isWayland) {
        connect(screen, &QObject::destroyed, this, [this]() {
            if (m_running) {
                handleCaptureError("the selected screen disappeared");
            }
        });
    }

    m_resolution = screen->geometry().size();
    m_lastDeliveredNs = -1;
    m_lastProblem.clear();
    m_seenActive = false;
    m_clock.start();
    m_generation.fetch_add(1);
    m_running = true;

    // On Wayland this starts an asynchronous portal request.  The chooser is
    // allowed to override the preselected QScreen, as required by compositors.
    m_capture->setActive(true);
    const QString selectionMessage = isWayland
        ? "the Wayland portal controls the final display selection"
        : "capturing the selected display";
    LogManager::instance().log(QString("Sender: requesting Linux screen capture for %1 (screen %2); %3")
                                .arg(m_screenName.isEmpty() ? screen->name() : m_screenName)
                                .arg(index)
                                .arg(selectionMessage));
    return true;
}

void ScreenCaptureLinux::stop() {
    if (!m_running && !m_capture && !m_session) {
        return;
    }

    m_running = false;
    m_seenActive = false;
    m_generation.fetch_add(1);
    m_frameProcessing.store(false);

    if (m_capture) {
        m_capture->setActive(false); // also cancels a pending portal request
    }
    if (m_session) {
        m_session->setVideoSink(nullptr);
        m_session->setScreenCapture(nullptr);
    }
    delete m_capture;
    m_capture = nullptr;
    delete m_session;
    m_session = nullptr;
    m_resolution = QSize();
}

void ScreenCaptureLinux::onVideoFrameChanged(const QVideoFrame& frame) {
    if (!m_running || !frame.isValid() || !m_frameWorker) {
        return;
    }

    const qint64 nowNs = m_clock.nsecsElapsed();
    const qint64 minimumIntervalNs = 1000000000LL / m_targetFps;
    if (m_lastDeliveredNs >= 0 && nowNs - m_lastDeliveredNs < minimumIntervalNs) {
        return;
    }
    if (m_frameProcessing.exchange(true)) {
        return; // Conversion is still running; skip this unencoded source frame.
    }
    m_lastDeliveredNs = nowNs;

    const quint64 generation = m_generation.load();
    const QVideoFrame frameCopy(frame);
    QPointer<ScreenCaptureLinux> self(this);
    const bool queued = QMetaObject::invokeMethod(m_frameWorker,
        [self, generation, frameCopy]() mutable {
            const ConvertedFrame converted = convertFrame(frameCopy);
            if (!self) {
                return;
            }
            self->m_frameProcessing.store(false);
            QMetaObject::invokeMethod(self, [self, generation, converted]() {
                if (!self || !self->m_running || self->m_generation.load() != generation) {
                    return;
                }
                if (!converted.warning.isEmpty()) {
                    qWarning().noquote() << "Sender:" << converted.warning;
                }
                if (!converted.error.isEmpty()) {
                    self->reportCaptureProblem(converted.error);
                    return;
                }
                self->m_resolution = converted.size;
                emit self->frameCaptured(converted.nv12, converted.size.width(), converted.size.height());
            }, Qt::QueuedConnection);
        }, Qt::QueuedConnection);

    if (!queued) {
        m_frameProcessing.store(false);
        reportCaptureProblem("could not queue a frame for the Linux capture worker");
    }
}

void ScreenCaptureLinux::reportCaptureProblem(const QString& message) {
    if (message == m_lastProblem) {
        return;
    }
    m_lastProblem = message;
    const QString fullMessage = "Linux screen capture: " + message;
    LogManager::instance().log("Sender: " + fullMessage);
    emit error(fullMessage);
}

void ScreenCaptureLinux::handleCaptureError(const QString& backendMessage) {
    if (!m_running) {
        return;
    }

    const QString lower = backendMessage.toLower();
    QString message;
    if (lower.contains("cancel")) {
        message = "screen sharing was cancelled in the Wayland portal";
    } else if (lower.contains("denied") || lower.contains("permission") || lower.contains("not allowed")) {
        message = "screen-sharing permission was denied by the Wayland portal";
    } else if (backendMessage.isEmpty()) {
        message = "PipeWire/portal capture stopped without an error message";
    } else {
        message = "PipeWire/portal capture failed: " + backendMessage;
    }
    reportCaptureProblem(message);
    stop();
}
