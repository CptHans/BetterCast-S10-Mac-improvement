#pragma once

#include <QObject>
#include <QByteArray>
#include <QList>
#include <QString>

#include <cstdint>

struct AVCodecContext;
struct AVFrame;
struct AVPacket;

// FFmpeg sender encoder.  H.264 remains available for the existing Windows
// receiver path; Linux creates this class in HEVC mode for the optimized
// Android receiver.
class VideoEncoderFF : public QObject {
    Q_OBJECT
public:
    enum class Codec {
        H264,
        HEVC,
    };

    explicit VideoEncoderFF(Codec codec = Codec::H264, QObject* parent = nullptr);
    ~VideoEncoderFF() override;

    bool init(int width, int height, int fps = 30, int bitrateMbps = 8);
    // Queued by the Linux controller so probing/opening an encoder never runs
    // in the GUI thread.
    void initializeAsync(int width, int height, int fps, int bitrateMbps);
    // Returns false for a fatal encode/reinitialization error.
    bool encode(const QByteArray& nv12Data, int width, int height);
    void requestKeyframe();
    void shutdown();

    bool isInitialized() const { return m_ctx != nullptr; }
    QString encoderName() const { return m_encoderName; }
    QString codecName() const;
    Codec codec() const { return m_codec; }

signals:
    // BetterCast Android payload: [8B little-endian PTS nanoseconds]
    // followed by AVCC 4-byte-big-endian-length NAL units.
    void encoded(const QByteArray& data);
    // Emitted after every encode call. Linux uses this to keep at most one
    // source frame queued to the off-UI-thread encoder.
    void encodingFinished(bool success);
    void encoderInitialized(bool success, const QString& encoderName);
    void error(const QString& message);

private:
    bool initInternal(int width, int height, int fps, int bitrateMbps, bool preserveTimeline);
    bool tryEncoder(const char* codecName, int width, int height, int fps, int bitrate);
    void releaseResources();
    bool copyNv12ToFrame(const QByteArray& nv12Data, int width, int height);

    QList<QByteArray> parseNalus(const uint8_t* data, int size) const;
    void cacheParameterSets(const QList<QByteArray>& nalus);
    void cacheExtradata();
    int naluType(const QByteArray& nalu) const;
    bool isIrap(const QList<QByteArray>& nalus) const;
    void appendAvccNalu(QByteArray& output, const QByteArray& nalu) const;

    AVCodecContext* m_ctx = nullptr;
    AVFrame* m_frame = nullptr;
    AVPacket* m_pkt = nullptr;
    int m_framePixelFormat = -1;
    Codec m_codec;
    int64_t m_frameCount = 0;
    int m_fps = 30;
    int m_bitrateMbps = 8;
    int m_width = 0;
    int m_height = 0;
    bool m_forceKeyframe = false;
    QString m_encoderName;
    int64_t m_lastOutputPtsNs = -1;

    // H.264 uses SPS/PPS. HEVC additionally requires VPS.
    QByteArray m_vps;
    QByteArray m_sps;
    QByteArray m_pps;
};
