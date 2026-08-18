#include "VideoEncoderFF.h"

#include <QDebug>
#include <QtEndian>

#include <algorithm>
#include <cstring>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libavutil/rational.h>
#include <libavutil/version.h>
}

#ifndef FF_PROFILE_H264_HIGH
#define FF_PROFILE_H264_HIGH 100
#endif
#ifndef FF_PROFILE_HEVC_MAIN
#define FF_PROFILE_HEVC_MAIN 1
#endif

namespace {

constexpr AVRational kNanosecondTimeBase{1, 1000000000};

QString ffmpegError(int error) {
    char buffer[AV_ERROR_MAX_STRING_SIZE] = {};
    av_strerror(error, buffer, sizeof(buffer));
    return QString::fromUtf8(buffer);
}

void setOptionalEncoderOption(AVCodecContext* context, const char* name, const char* value) {
    if (!context || !context->priv_data) {
        return;
    }
    const int result = av_opt_set(context->priv_data, name, value, 0);
    if (result < 0) {
        // FFmpeg changes NVENC private options across releases. These options
        // improve latency but are not required for a valid HEVC stream.
        qDebug().noquote() << QString("Sender: encoder option %1=%2 unavailable (%3); continuing")
                                  .arg(QString::fromLatin1(name))
                                  .arg(QString::fromLatin1(value))
                                  .arg(ffmpegError(result));
    }
}

bool hasStartCodeAt(const uint8_t* data, int size, int offset, int* length) {
    if (offset + 4 <= size && data[offset] == 0 && data[offset + 1] == 0 &&
        data[offset + 2] == 0 && data[offset + 3] == 1) {
        *length = 4;
        return true;
    }
    if (offset + 3 <= size && data[offset] == 0 && data[offset + 1] == 0 && data[offset + 2] == 1) {
        *length = 3;
        return true;
    }
    return false;
}

int findStartCode(const uint8_t* data, int size, int from, int* length) {
    for (int offset = from; offset < size; ++offset) {
        if (hasStartCodeAt(data, size, offset, length)) {
            return offset;
        }
    }
    return -1;
}

const AVPixelFormat* supportedPixelFormats(const AVCodec* codec) {
#if LIBAVCODEC_VERSION_INT >= AV_VERSION_INT(61, 13, 100)
    const void* configurations = nullptr;
    if (avcodec_get_supported_config(nullptr, codec, AV_CODEC_CONFIG_PIX_FORMAT, 0,
                                     &configurations, nullptr) < 0) {
        return nullptr;
    }
    return static_cast<const AVPixelFormat*>(configurations);
#else
    return codec->pix_fmts;
#endif
}

bool supportsPixelFormat(const AVPixelFormat* formats, AVPixelFormat wanted) {
    if (!formats) {
        return true;
    }
    for (const AVPixelFormat* format = formats; *format != AV_PIX_FMT_NONE; ++format) {
        if (*format == wanted) {
            return true;
        }
    }
    return false;
}

} // namespace

VideoEncoderFF::VideoEncoderFF(Codec codec, QObject* parent)
    : QObject(parent)
    , m_codec(codec)
{
}

VideoEncoderFF::~VideoEncoderFF() {
    shutdown();
}

QString VideoEncoderFF::codecName() const {
    return m_codec == Codec::HEVC ? "HEVC" : "H.264";
}

bool VideoEncoderFF::tryEncoder(const char* codecName, int width, int height, int fps, int bitrate) {
    const AVCodec* codec = avcodec_find_encoder_by_name(codecName);
    if (!codec) {
        qDebug() << "Sender:" << codecName << "is not present in this FFmpeg build";
        return false;
    }

    const AVPixelFormat* formats = supportedPixelFormats(codec);
    AVPixelFormat pixelFormat = supportsPixelFormat(formats, AV_PIX_FMT_NV12)
        ? AV_PIX_FMT_NV12
        : (supportsPixelFormat(formats, AV_PIX_FMT_YUV420P) ? AV_PIX_FMT_YUV420P : AV_PIX_FMT_NONE);
    if (pixelFormat == AV_PIX_FMT_NONE) {
        qDebug() << "Sender:" << codecName << "does not accept 8-bit NV12 or yuv420p input";
        return false;
    }

    AVCodecContext* context = avcodec_alloc_context3(codec);
    if (!context) {
        qWarning() << "Sender: unable to allocate context for" << codecName;
        return false;
    }

    context->width = width;
    context->height = height;
    context->time_base = AVRational{1, fps};
    context->framerate = AVRational{fps, 1};
    context->pix_fmt = pixelFormat;
    context->bit_rate = bitrate;
    context->rc_max_rate = m_codec == Codec::HEVC ? bitrate : bitrate * 3 / 2;
    context->rc_buffer_size = m_codec == Codec::HEVC
        ? std::max(bitrate / 2, 1000000) // bounded, <= 0.5s at target bitrate
        : bitrate;
    context->gop_size = std::max(m_codec == Codec::HEVC ? fps * 2 : fps * 5, 1);
    context->keyint_min = std::max(fps, 1);
    context->max_b_frames = 0;
    context->flags |= AV_CODEC_FLAG_LOW_DELAY;
    context->thread_count = 0;
    context->profile = m_codec == Codec::HEVC ? FF_PROFILE_HEVC_MAIN : FF_PROFILE_H264_HIGH;

    if (m_codec == Codec::HEVC && std::strcmp(codecName, "hevc_nvenc") == 0) {
        // All are best-effort because packaged FFmpeg/NVENC versions expose
        // slightly different private options.
        setOptionalEncoderOption(context, "preset", "p1");
        setOptionalEncoderOption(context, "tune", "ull");
        setOptionalEncoderOption(context, "zerolatency", "1");
        setOptionalEncoderOption(context, "rc", "vbr");
        setOptionalEncoderOption(context, "rc-lookahead", "0");
        setOptionalEncoderOption(context, "delay", "0");
        setOptionalEncoderOption(context, "bf", "0");
        setOptionalEncoderOption(context, "forced-idr", "1");
        setOptionalEncoderOption(context, "repeat_headers", "1");
        setOptionalEncoderOption(context, "spatial-aq", "1");
        setOptionalEncoderOption(context, "temporal-aq", "0");
    } else if (m_codec == Codec::HEVC && std::strcmp(codecName, "libx265") == 0) {
        setOptionalEncoderOption(context, "preset", "ultrafast");
        setOptionalEncoderOption(context, "tune", "zerolatency");
        const QString params = QString("repeat-headers=1:bframes=0:rc-lookahead=0:scenecut=0:keyint=%1:min-keyint=%1")
                                   .arg(context->gop_size);
        setOptionalEncoderOption(context, "x265-params", params.toUtf8().constData());
    } else if (std::strcmp(codecName, "libx264") == 0) {
        // Preserve the existing Windows H.264 behaviour, including its
        // software fallback, while using the same no-B-frame timing policy.
        setOptionalEncoderOption(context, "preset", "veryfast");
        setOptionalEncoderOption(context, "tune", "zerolatency");
        setOptionalEncoderOption(context, "aq-mode", "2");
    } else if (std::strstr(codecName, "nvenc")) {
        setOptionalEncoderOption(context, "preset", "p4");
        setOptionalEncoderOption(context, "tune", "ull");
        setOptionalEncoderOption(context, "zerolatency", "1");
        setOptionalEncoderOption(context, "rc", "vbr");
        setOptionalEncoderOption(context, "rc-lookahead", "0");
        setOptionalEncoderOption(context, "spatial-aq", "1");
        setOptionalEncoderOption(context, "temporal-aq", "1");
    } else if (std::strstr(codecName, "amf")) {
        setOptionalEncoderOption(context, "usage", "ultralowlatency");
        setOptionalEncoderOption(context, "rc", "vbr_peak");
        setOptionalEncoderOption(context, "quality", "balanced");
    } else if (std::strstr(codecName, "qsv")) {
        setOptionalEncoderOption(context, "preset", "veryfast");
    }

    const int openResult = avcodec_open2(context, codec, nullptr);
    if (openResult < 0) {
        qWarning().noquote() << QString("Sender: encoder %1 failed to open: %2")
                                  .arg(QString::fromUtf8(codecName), ffmpegError(openResult));
        avcodec_free_context(&context);
        return false;
    }

    m_ctx = context;
    m_framePixelFormat = static_cast<int>(pixelFormat);
    m_encoderName = QString::fromUtf8(codecName);
    cacheExtradata();
    qInfo().noquote() << QString("Sender: using %1 encoder (%2 input) at %3x%4 @ %5 FPS, %6 Mbps")
                           .arg(QString::fromUtf8(codecName), QString::fromUtf8(av_get_pix_fmt_name(pixelFormat)))
                           .arg(width).arg(height).arg(fps).arg(bitrate / 1000000);
    return true;
}

bool VideoEncoderFF::init(int width, int height, int fps, int bitrateMbps) {
    return initInternal(width, height, fps, bitrateMbps, false);
}

void VideoEncoderFF::initializeAsync(int width, int height, int fps, int bitrateMbps) {
    const bool success = init(width, height, fps, bitrateMbps);
    emit encoderInitialized(success, success ? m_encoderName : QString());
}

bool VideoEncoderFF::initInternal(int width, int height, int fps, int bitrateMbps, bool preserveTimeline) {
    if (width < 2 || height < 2 || (width & 1) || (height & 1)) {
        emit error(QString("%1 encoder requires even dimensions; got %2x%3")
                       .arg(codecName()).arg(width).arg(height));
        return false;
    }
    if (fps < 1 || fps > 120 || bitrateMbps < 1 || bitrateMbps > 1000) {
        emit error(QString("invalid %1 encoder settings (%2 FPS, %3 Mbps)")
                       .arg(codecName()).arg(fps).arg(bitrateMbps));
        return false;
    }

    releaseResources();
    if (!preserveTimeline) {
        m_frameCount = 0;
        m_lastOutputPtsNs = -1;
    }
    m_fps = fps;
    m_bitrateMbps = bitrateMbps;
    m_width = width;
    m_height = height;
    const int bitrate = bitrateMbps * 1000000;

    if (m_codec == Codec::HEVC) {
        // Optimized Android accepts HEVC only. Never fall back to H.264 here.
        if (!tryEncoder("hevc_nvenc", width, height, fps, bitrate)) {
            qWarning() << "Sender: HEVC NVENC unavailable; trying libx265 software fallback (higher CPU/latency)";
            tryEncoder("libx265", width, height, fps, bitrate);
        }
    } else {
        const char* encoders[] = {"h264_nvenc", "h264_amf", "h264_qsv", "h264_vaapi", "libx264", nullptr};
        for (int index = 0; encoders[index] && !m_ctx; ++index) {
            tryEncoder(encoders[index], width, height, fps, bitrate);
        }
    }

    if (!m_ctx) {
        emit error(m_codec == Codec::HEVC
                       ? "No HEVC encoder could be opened. Install an NVENC-capable FFmpeg build or libx265."
                       : "No H.264 encoder available. Install FFmpeg with libx264.");
        return false;
    }

    m_frame = av_frame_alloc();
    if (!m_frame) {
        emit error("Failed to allocate encoder frame");
        releaseResources();
        return false;
    }
    m_frame->format = m_framePixelFormat;
    m_frame->width = width;
    m_frame->height = height;
    if (av_frame_get_buffer(m_frame, 32) < 0) {
        emit error("Failed to allocate encoder frame buffer");
        releaseResources();
        return false;
    }

    m_pkt = av_packet_alloc();
    if (!m_pkt) {
        emit error("Failed to allocate encoder packet");
        releaseResources();
        return false;
    }
    m_forceKeyframe = true;
    return true;
}

bool VideoEncoderFF::copyNv12ToFrame(const QByteArray& nv12Data, int width, int height) {
    const int expectedSize = width * height * 3 / 2;
    if (nv12Data.size() < expectedSize) {
        emit error(QString("captured NV12 frame is too short (%1 bytes; expected %2)")
                       .arg(nv12Data.size()).arg(expectedSize));
        return false;
    }
    if (av_frame_make_writable(m_frame) < 0) {
        emit error("FFmpeg could not make the encoder frame writable");
        return false;
    }

    const auto* sourceY = reinterpret_cast<const uint8_t*>(nv12Data.constData());
    const auto* sourceUv = sourceY + width * height;
    for (int row = 0; row < height; ++row) {
        std::memcpy(m_frame->data[0] + row * m_frame->linesize[0], sourceY + row * width, width);
    }

    if (m_framePixelFormat == AV_PIX_FMT_NV12) {
        for (int row = 0; row < height / 2; ++row) {
            std::memcpy(m_frame->data[1] + row * m_frame->linesize[1],
                        sourceUv + row * width, width);
        }
        return true;
    }
    if (m_framePixelFormat == AV_PIX_FMT_YUV420P) {
        for (int row = 0; row < height / 2; ++row) {
            const auto* sourceRow = sourceUv + row * width;
            auto* destinationU = m_frame->data[1] + row * m_frame->linesize[1];
            auto* destinationV = m_frame->data[2] + row * m_frame->linesize[2];
            for (int column = 0; column < width / 2; ++column) {
                destinationU[column] = sourceRow[column * 2];
                destinationV[column] = sourceRow[column * 2 + 1];
            }
        }
        return true;
    }

    emit error("Selected encoder has an unsupported input pixel format");
    return false;
}

QList<QByteArray> VideoEncoderFF::parseNalus(const uint8_t* data, int size) const {
    QList<QByteArray> nalus;
    if (!data || size <= 0) {
        return nalus;
    }

    int startCodeLength = 0;
    const int firstStartCode = findStartCode(data, size, 0, &startCodeLength);
    if (firstStartCode == 0) {
        int position = firstStartCode;
        while (position >= 0) {
            int currentStartCodeLength = 0;
            if (!hasStartCodeAt(data, size, position, &currentStartCodeLength)) {
                break;
            }
            const int naluStart = position + currentStartCodeLength;
            int nextStartCodeLength = 0;
            const int nextStartCode = findStartCode(data, size, naluStart, &nextStartCodeLength);
            int naluEnd = nextStartCode >= 0 ? nextStartCode : size;
            // Annex-B permits zero padding before the following start code.
            while (naluEnd > naluStart && data[naluEnd - 1] == 0) {
                --naluEnd;
            }
            if (naluEnd > naluStart) {
                nalus.append(QByteArray(reinterpret_cast<const char*>(data + naluStart), naluEnd - naluStart));
            }
            position = nextStartCode;
        }
        return nalus;
    }

    // Some encoder wrappers already return 4-byte-length-prefixed access units.
    // Check this before accepting a non-leading Annex-B start code, because a
    // valid AVCC length field may itself contain 00 00 01.
    int offset = 0;
    bool validLengthPrefixed = true;
    while (offset + 4 <= size) {
        const uint32_t length = qFromBigEndian<uint32_t>(data + offset);
        offset += 4;
        if (length == 0 || length > static_cast<uint32_t>(size - offset)) {
            validLengthPrefixed = false;
            break;
        }
        nalus.append(QByteArray(reinterpret_cast<const char*>(data + offset), static_cast<int>(length)));
        offset += static_cast<int>(length);
    }
    if (validLengthPrefixed && offset == size && !nalus.isEmpty()) {
        return nalus;
    }

    if (firstStartCode > 0) {
        nalus.clear();
        int position = firstStartCode;
        while (position >= 0) {
            int currentStartCodeLength = 0;
            if (!hasStartCodeAt(data, size, position, &currentStartCodeLength)) {
                break;
            }
            const int naluStart = position + currentStartCodeLength;
            int nextStartCodeLength = 0;
            const int nextStartCode = findStartCode(data, size, naluStart, &nextStartCodeLength);
            int naluEnd = nextStartCode >= 0 ? nextStartCode : size;
            while (naluEnd > naluStart && data[naluEnd - 1] == 0) {
                --naluEnd;
            }
            if (naluEnd > naluStart) {
                nalus.append(QByteArray(reinterpret_cast<const char*>(data + naluStart), naluEnd - naluStart));
            }
            position = nextStartCode;
        }
        if (!nalus.isEmpty()) {
            return nalus;
        }
    }

    // Raw single-NAL output is uncommon but valid from a few wrappers.
    nalus.clear();
    nalus.append(QByteArray(reinterpret_cast<const char*>(data), size));
    return nalus;
}

int VideoEncoderFF::naluType(const QByteArray& nalu) const {
    if (nalu.isEmpty()) {
        return -1;
    }
    const uint8_t first = static_cast<uint8_t>(nalu.at(0));
    return m_codec == Codec::HEVC ? ((first & 0x7e) >> 1) : (first & 0x1f);
}

void VideoEncoderFF::cacheParameterSets(const QList<QByteArray>& nalus) {
    for (const QByteArray& nalu : nalus) {
        const int type = naluType(nalu);
        if (m_codec == Codec::HEVC) {
            if (type == 32) m_vps = nalu;
            else if (type == 33) m_sps = nalu;
            else if (type == 34) m_pps = nalu;
        } else {
            if (type == 7) m_sps = nalu;
            else if (type == 8) m_pps = nalu;
        }
    }
}

void VideoEncoderFF::cacheExtradata() {
    if (!m_ctx || !m_ctx->extradata || m_ctx->extradata_size <= 0) {
        return;
    }

    const uint8_t* data = m_ctx->extradata;
    const int size = m_ctx->extradata_size;
    const int firstByte = size > 0 ? data[0] : 0;

    if (m_codec == Codec::H264 && size >= 7 && firstByte == 1) {
        // AVCDecoderConfigurationRecord (avcC).
        int offset = 5;
        const int spsCount = data[offset++] & 0x1f;
        QList<QByteArray> nalus;
        for (int index = 0; index < spsCount && offset + 2 <= size; ++index) {
            const int length = (data[offset] << 8) | data[offset + 1];
            offset += 2;
            if (length <= 0 || offset + length > size) break;
            nalus.append(QByteArray(reinterpret_cast<const char*>(data + offset), length));
            offset += length;
        }
        if (offset < size) {
            const int ppsCount = data[offset++];
            for (int index = 0; index < ppsCount && offset + 2 <= size; ++index) {
                const int length = (data[offset] << 8) | data[offset + 1];
                offset += 2;
                if (length <= 0 || offset + length > size) break;
                nalus.append(QByteArray(reinterpret_cast<const char*>(data + offset), length));
                offset += length;
            }
        }
        cacheParameterSets(nalus);
        return;
    }

    if (m_codec == Codec::HEVC && size >= 23 && firstByte == 1) {
        // HEVCDecoderConfigurationRecord (hvcC), whose NAL arrays start at byte 23.
        int offset = 23;
        const int arrayCount = data[22];
        QList<QByteArray> nalus;
        for (int array = 0; array < arrayCount && offset + 3 <= size; ++array) {
            ++offset; // completeness/reserved bits + NAL unit type
            const int naluCount = (data[offset] << 8) | data[offset + 1];
            offset += 2;
            for (int index = 0; index < naluCount && offset + 2 <= size; ++index) {
                const int length = (data[offset] << 8) | data[offset + 1];
                offset += 2;
                if (length <= 0 || offset + length > size) break;
                nalus.append(QByteArray(reinterpret_cast<const char*>(data + offset), length));
                offset += length;
            }
        }
        cacheParameterSets(nalus);
        if (!nalus.isEmpty()) return;
    }

    cacheParameterSets(parseNalus(data, size));
}

bool VideoEncoderFF::isIrap(const QList<QByteArray>& nalus) const {
    for (const QByteArray& nalu : nalus) {
        const int type = naluType(nalu);
        if ((m_codec == Codec::HEVC && type >= 16 && type <= 23) ||
            (m_codec == Codec::H264 && type == 5)) {
            return true;
        }
    }
    return false;
}

void VideoEncoderFF::appendAvccNalu(QByteArray& output, const QByteArray& nalu) const {
    if (nalu.isEmpty()) {
        return;
    }
    const uint32_t length = qToBigEndian(static_cast<uint32_t>(nalu.size()));
    output.append(reinterpret_cast<const char*>(&length), sizeof(length));
    output.append(nalu);
}

bool VideoEncoderFF::encode(const QByteArray& nv12Data, int width, int height) {
    if (!m_ctx || !m_frame || !m_pkt) {
        emit encodingFinished(false);
        return false;
    }
    if (width != m_width || height != m_height) {
        qWarning() << "Sender: captured size changed from" << m_width << "x" << m_height
                   << "to" << width << "x" << height << "; reinitializing" << codecName() << "encoder";
        if (!initInternal(width, height, m_fps, m_bitrateMbps, true)) {
            emit error(QString("Failed to reinitialize %1 encoder after a resolution change").arg(codecName()));
            emit encodingFinished(false);
            return false;
        }
    }
    if (!copyNv12ToFrame(nv12Data, width, height)) {
        emit encodingFinished(false);
        return false;
    }

    m_frame->pts = m_frameCount++;
    if (m_forceKeyframe) {
        m_frame->pict_type = AV_PICTURE_TYPE_I;
        m_frame->flags |= AV_FRAME_FLAG_KEY;
        m_forceKeyframe = false;
    } else {
        m_frame->pict_type = AV_PICTURE_TYPE_NONE;
        m_frame->flags &= ~AV_FRAME_FLAG_KEY;
    }

    const int sendResult = avcodec_send_frame(m_ctx, m_frame);
    if (sendResult < 0) {
        emit error(QString("%1 encoder rejected a frame: %2").arg(codecName(), ffmpegError(sendResult)));
        emit encodingFinished(false);
        return false;
    }

    while (true) {
        const int receiveResult = avcodec_receive_packet(m_ctx, m_pkt);
        if (receiveResult == AVERROR(EAGAIN) || receiveResult == AVERROR_EOF) {
            break;
        }
        if (receiveResult < 0) {
            emit error(QString("%1 encoder could not produce a packet: %2")
                           .arg(codecName(), ffmpegError(receiveResult)));
            emit encodingFinished(false);
            return false;
        }

        const QList<QByteArray> nalus = parseNalus(m_pkt->data, m_pkt->size);
        cacheParameterSets(nalus);
        if (nalus.isEmpty()) {
            av_packet_unref(m_pkt);
            continue;
        }

        const int64_t packetPts = m_pkt->pts == AV_NOPTS_VALUE ? m_frame->pts : m_pkt->pts;
        int64_t ptsNs = av_rescale_q_rnd(packetPts, m_ctx->time_base, kNanosecondTimeBase,
                                          static_cast<AVRounding>(AV_ROUND_NEAR_INF | AV_ROUND_PASS_MINMAX));
        if (ptsNs < 0) ptsNs = 0;
        if (ptsNs <= m_lastOutputPtsNs) ptsNs = m_lastOutputPtsNs + 1;
        m_lastOutputPtsNs = ptsNs;

        bool packetHasVps = false;
        bool packetHasSps = false;
        bool packetHasPps = false;
        for (const QByteArray& nalu : nalus) {
            const int type = naluType(nalu);
            packetHasVps = packetHasVps || (m_codec == Codec::HEVC && type == 32);
            packetHasSps = packetHasSps || (m_codec == Codec::HEVC ? type == 33 : type == 7);
            packetHasPps = packetHasPps || (m_codec == Codec::HEVC ? type == 34 : type == 8);
        }

        QByteArray payload;
        payload.reserve(8 + m_pkt->size + m_vps.size() + m_sps.size() + m_pps.size() + 32);
        const quint64 littleEndianPts = qToLittleEndian(static_cast<quint64>(ptsNs));
        payload.append(reinterpret_cast<const char*>(&littleEndianPts), sizeof(littleEndianPts));

        const bool needsHeaders = (m_pkt->flags & AV_PKT_FLAG_KEY) || isIrap(nalus);
        if (m_codec == Codec::HEVC && needsHeaders &&
            (m_vps.isEmpty() || m_sps.isEmpty() || m_pps.isEmpty())) {
            av_packet_unref(m_pkt);
            emit error("HEVC encoder produced an IRAP frame without complete VPS/SPS/PPS headers");
            emit encodingFinished(false);
            return false;
        }
        if (needsHeaders) {
            if (m_codec == Codec::HEVC && !packetHasVps && !m_vps.isEmpty()) appendAvccNalu(payload, m_vps);
            if (!packetHasSps && !m_sps.isEmpty()) appendAvccNalu(payload, m_sps);
            if (!packetHasPps && !m_pps.isEmpty()) appendAvccNalu(payload, m_pps);
        }
        for (const QByteArray& nalu : nalus) {
            appendAvccNalu(payload, nalu);
        }

        emit encoded(payload);
        av_packet_unref(m_pkt);
    }
    emit encodingFinished(true);
    return true;
}

void VideoEncoderFF::requestKeyframe() {
    m_forceKeyframe = true;
}

void VideoEncoderFF::releaseResources() {
    if (m_pkt) {
        av_packet_free(&m_pkt);
        m_pkt = nullptr;
    }
    if (m_frame) {
        av_frame_free(&m_frame);
        m_frame = nullptr;
    }
    if (m_ctx) {
        avcodec_free_context(&m_ctx);
        m_ctx = nullptr;
    }
    m_framePixelFormat = AV_PIX_FMT_NONE;
    m_width = 0;
    m_height = 0;
    m_encoderName.clear();
    m_vps.clear();
    m_sps.clear();
    m_pps.clear();
}

void VideoEncoderFF::shutdown() {
    releaseResources();
    m_frameCount = 0;
    m_lastOutputPtsNs = -1;
    m_forceKeyframe = false;
}
