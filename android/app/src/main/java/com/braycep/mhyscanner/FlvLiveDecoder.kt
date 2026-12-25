package com.braycep.mhyscanner

import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 轻量 FLV 拉流解码器：只解析视频 tag，把 AVC/HEVC 样本送入 MediaCodec，
 * 输出 YUV 帧后直接用 Y 平面识别二维码。不依赖 FFmpeg。
 */
class FlvLiveDecoder(
    private val urls: List<String>,
    private val platform: String,
    private val onQr: (GameQr) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onEnded: (String?) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val found = AtomicBoolean(false)
    private val framesReceived = AtomicLong(0)
    private val framesDecoded = AtomicLong(0)
    @Volatile private var call: okhttp3.Call? = null
    @Volatile private var networkThread: Thread? = null
    @Volatile private var codecThread: Thread? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var imageReader: ImageReader? = null
    @Volatile private var imageThread: HandlerThread? = null
    private val sampleQueue = ArrayBlockingQueue<Sample>(90)
    @Volatile private var lastDecodeAt = 0L
    @Volatile private var lastStatusAt = 0L

    private data class Sample(
        val data: ByteArray,
        val ptsUs: Long,
        val keyFrame: Boolean,
        val config: Boolean = false
    )

    private data class CodecConfig(
        val mime: String,
        val csd: ByteArray,
        val width: Int,
        val height: Int,
        val lengthSize: Int
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        networkThread = Thread({ runNetwork() }, "flv-network").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { call?.cancel() }
        sampleQueue.clear()
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { imageThread?.quitSafely() }
        imageThread = null
        networkThread?.interrupt()
        codecThread?.interrupt()
    }

    private fun runNetwork() {
        var lastError: String? = null
        for ((index, url) in urls.withIndex()) {
            if (!running.get() || found.get()) break
            try {
                onStatus("正在连接直播流 ${index + 1}/${urls.size}")
                AppLogger.log("尝试直播拉流地址 ${index + 1}/${urls.size}")
                streamOne(url)
                if (framesReceived.get() > 0) break
            } catch (e: Exception) {
                if (!running.get() || found.get()) break
                lastError = e.message ?: e.javaClass.simpleName
                AppLogger.log("直播拉流失败：$lastError")
            }
        }
        if (running.get() && !found.get()) {
            onEnded(lastError)
        }
    }

    private fun streamOne(url: String) {
        val referer = if (platform == "bilibili") {
            "https://live.bilibili.com/"
        } else {
            "https://live.douyin.com/"
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", referer)
            .header("Accept", "*/*")
            .build()
        val currentCall = CLIENT.newCall(request)
        call = currentCall
        currentCall.execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("拉流 HTTP ${response.code}")
            }
            val body = response.body ?: throw IllegalStateException("拉流响应为空")
            parseFlv(BufferedInputStream(body.byteStream(), 256 * 1024))
        }
    }

    private fun parseFlv(input: InputStream) {
        val header = readFully(input, 9)
        if (!(header[0] == 'F'.code.toByte() &&
                header[1] == 'L'.code.toByte() &&
                header[2] == 'V'.code.toByte())
        ) {
            throw IllegalStateException("直播流不是 FLV 格式")
        }
        val headerSize = readU32(header, 5).toInt()
        if (headerSize > 9) skipFully(input, (headerSize - 9).toLong())
        skipFully(input, 4) // PreviousTagSize0

        var config: CodecConfig? = null
        while (running.get() && !found.get()) {
            val tagHeader = try {
                readFully(input, 11)
            } catch (_: EOFException) {
                break
            }
            val type = tagHeader[0].toInt() and 0xff
            val dataSize = readU24(tagHeader, 1)
            val timestampMs = readU24(tagHeader, 4).toLong() or
                ((tagHeader[7].toLong() and 0xff) shl 24)
            if (dataSize < 0 || dataSize > 32 * 1024 * 1024) {
                throw IllegalStateException("FLV tag 大小异常：$dataSize")
            }
            val data = readFully(input, dataSize)
            skipFully(input, 4) // PreviousTagSize
            if (type != 9 || data.size < 5) continue

            val frameType = (data[0].toInt() shr 4) and 0x0f
            val codecId = data[0].toInt() and 0x0f
            val packetType = data[1].toInt() and 0xff
            val compositionMs = readI24(data, 2)
            val payload = data.copyOfRange(5, data.size)

            when (packetType) {
                0 -> {
                    config = when (codecId) {
                        7 -> parseAvcConfig(payload)
                        12 -> parseHevcConfig(payload)
                        else -> throw IllegalStateException("不支持的直播视频编码 codecId=$codecId")
                    }
                    AppLogger.log(
                        "直播解码器配置 ${config.mime} ${config.width}x${config.height}"
                    )
                    startCodec(config)
                    enqueue(Sample(config.csd, 0, keyFrame = true, config = true))
                }
                1 -> {
                    val currentConfig = config ?: continue
                    val annexB = lengthPrefixedToAnnexB(payload, currentConfig.lengthSize)
                    if (annexB.isEmpty()) continue
                    framesReceived.incrementAndGet()
                    val ptsUs = (timestampMs + compositionMs).coerceAtLeast(0) * 1000
                    enqueue(Sample(annexB, ptsUs, frameType == 1))
                    maybeReportProgress()
                }
                2 -> Unit // end of sequence
            }
        }
    }

    private fun enqueue(sample: Sample) {
        if (!running.get() || found.get()) return
        if (sample.keyFrame && sampleQueue.size > 45) {
            sampleQueue.clear()
        }
        if (!sampleQueue.offer(sample)) {
            // 解码跟不上时丢弃旧的非关键帧，始终识别最新画面。
            val iterator = sampleQueue.iterator()
            while (iterator.hasNext()) {
                val old = iterator.next()
                if (!old.keyFrame && !old.config) {
                    iterator.remove()
                    break
                }
            }
            sampleQueue.offer(sample)
        }
    }

    private fun startCodec(config: CodecConfig) {
        if (codec != null) return
        val width = config.width.coerceIn(320, 1920)
        val height = config.height.coerceIn(180, 1080)
        val thread = HandlerThread("flv-image-reader").apply { start() }
        imageThread = thread
        val reader = ImageReader.newInstance(
            width,
            height,
            ImageFormat.YUV_420_888,
            3
        )
        imageReader = reader
        reader.setOnImageAvailableListener({ availableReader ->
            val image = runCatching { availableReader.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            try {
                framesDecoded.incrementAndGet()
                val now = System.currentTimeMillis()
                if (running.get() && !found.get() && now - lastDecodeAt >= 180) {
                    lastDecodeAt = now
                    QrDecoder.decodeYuvImage(image)?.let { qr ->
                        if (found.compareAndSet(false, true)) {
                            AppLogger.log("直播二维码识别成功 game=${qr.gameName} ticket=${qr.ticket}")
                            onQr(qr)
                        }
                    }
                }
            } catch (e: Exception) {
                AppLogger.log("直播帧识别异常：${e.message}")
            } finally {
                image.close()
            }
        }, Handler(thread.looper))

        val format = MediaFormat.createVideoFormat(config.mime, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_WIDTH, 1920)
            setInteger(MediaFormat.KEY_MAX_HEIGHT, 1080)
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(config.csd))
        }
        val decoder = MediaCodec.createDecoderByType(config.mime)
        decoder.configure(format, reader.surface, null, 0)
        decoder.start()
        codec = decoder
        codecThread = Thread({ runCodec(decoder) }, "flv-codec").apply {
            isDaemon = true
            start()
        }
    }

    private fun runCodec(decoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get() && !found.get()) {
                val sample = sampleQueue.poll(100, TimeUnit.MILLISECONDS)
                if (sample != null) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inputIndex)
                        if (buffer != null) {
                            buffer.clear()
                            buffer.put(sample.data)
                            val flags = if (sample.config) {
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                            } else {
                                0
                            }
                            decoder.queueInputBuffer(
                                inputIndex,
                                0,
                                sample.data.size,
                                sample.ptsUs,
                                flags
                            )
                        }
                    }
                }
                var outputIndex = decoder.dequeueOutputBuffer(info, 0)
                while (outputIndex >= 0) {
                    decoder.releaseOutputBuffer(outputIndex, true)
                    outputIndex = decoder.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (e: Exception) {
            if (running.get() && !found.get()) {
                AppLogger.log("直播解码器异常：${e.message}")
                onEnded("直播解码失败：${e.message}")
            }
        }
    }

    private fun maybeReportProgress() {
        val now = System.currentTimeMillis()
        if (now - lastStatusAt < 5000) return
        lastStatusAt = now
        val message =
            "直播监视中：收到 ${framesReceived.get()} 帧，已解码 ${framesDecoded.get()} 帧"
        AppLogger.log(message)
        onStatus(message)
    }

    private fun parseAvcConfig(data: ByteArray): CodecConfig {
        require(data.size >= 7) { "AVC 配置损坏" }
        val lengthSize = (data[4].toInt() and 0x03) + 1
        var offset = 5
        val spsCount = data[offset++].toInt() and 0x1f
        val csd = ByteArrayOutputStream()
        var width = 1280
        var height = 720
        repeat(spsCount) {
            val length = readU16(data, offset)
            offset += 2
            val sps = data.copyOfRange(offset, offset + length)
            offset += length
            writeAnnexB(csd, sps)
            parseAvcSpsSize(sps)?.let {
                width = it.first
                height = it.second
            }
        }
        val ppsCount = data[offset++].toInt() and 0xff
        repeat(ppsCount) {
            val length = readU16(data, offset)
            offset += 2
            val pps = data.copyOfRange(offset, offset + length)
            offset += length
            writeAnnexB(csd, pps)
        }
        return CodecConfig(MediaFormat.MIMETYPE_VIDEO_AVC, csd.toByteArray(), width, height, lengthSize)
    }

    private fun parseHevcConfig(data: ByteArray): CodecConfig {
        require(data.size >= 23) { "HEVC 配置损坏" }
        val lengthSize = (data[21].toInt() and 0x03) + 1
        var offset = 22
        val arrayCount = data[offset++].toInt() and 0xff
        val csd = ByteArrayOutputStream()
        repeat(arrayCount) {
            if (offset + 3 > data.size) return@repeat
            offset++ // nal_unit_type
            val nalCount = readU16(data, offset)
            offset += 2
            repeat(nalCount) {
                if (offset + 2 > data.size) return@repeat
                val length = readU16(data, offset)
                offset += 2
                if (offset + length > data.size) return@repeat
                val nal = data.copyOfRange(offset, offset + length)
                offset += length
                writeAnnexB(csd, nal)
            }
        }
        // HEVC SPS 尺寸解析较复杂；解码器会按实际码流输出，Reader 使用 1080p 上限。
        return CodecConfig(
            MediaFormat.MIMETYPE_VIDEO_HEVC,
            csd.toByteArray(),
            1920,
            1080,
            lengthSize
        )
    }

    private fun lengthPrefixedToAnnexB(data: ByteArray, lengthSize: Int): ByteArray {
        if (data.size >= 4 &&
            data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 0 && data[3].toInt() == 1
        ) {
            return data
        }
        val output = ByteArrayOutputStream(data.size + 32)
        var offset = 0
        while (offset + lengthSize <= data.size) {
            var length = 0
            repeat(lengthSize) {
                length = (length shl 8) or (data[offset++].toInt() and 0xff)
            }
            if (length <= 0 || offset + length > data.size) break
            writeAnnexB(output, data.copyOfRange(offset, offset + length))
            offset += length
        }
        return output.toByteArray()
    }

    private fun writeAnnexB(output: ByteArrayOutputStream, nal: ByteArray) {
        output.write(byteArrayOf(0, 0, 0, 1))
        output.write(nal)
    }

    private fun parseAvcSpsSize(sps: ByteArray): Pair<Int, Int>? {
        return runCatching {
            val rbsp = removeEmulationPrevention(sps.copyOfRange(1, sps.size))
            val reader = BitReader(rbsp)
            val profileIdc = reader.u(8)
            reader.u(8) // constraint flags
            reader.u(8) // level
            reader.ue() // sps id
            if (profileIdc in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                val chromaFormat = reader.ue()
                if (chromaFormat == 3) reader.u(1)
                reader.ue() // bit_depth_luma_minus8
                reader.ue() // bit_depth_chroma_minus8
                reader.u(1) // qpprime
                if (reader.u(1) == 1) {
                    val scalingCount = if (chromaFormat != 3) 8 else 12
                    repeat(scalingCount) {
                        if (reader.u(1) == 1) {
                            val size = if (it < 6) 16 else 64
                            var lastScale = 8
                            var nextScale = 8
                            repeat(size) {
                                if (nextScale != 0) {
                                    val delta = reader.se()
                                    nextScale = (lastScale + delta + 256) % 256
                                }
                                lastScale = if (nextScale == 0) lastScale else nextScale
                            }
                        }
                    }
                }
            }
            reader.ue() // log2_max_frame_num_minus4
            val pocType = reader.ue()
            when (pocType) {
                0 -> reader.ue()
                1 -> {
                    reader.u(1)
                    reader.se()
                    reader.se()
                    repeat(reader.ue()) { reader.se() }
                }
            }
            reader.ue() // max_num_ref_frames
            reader.u(1) // gaps
            val widthMbsMinus1 = reader.ue()
            val heightMapMinus1 = reader.ue()
            val frameMbsOnly = reader.u(1)
            if (frameMbsOnly == 0) reader.u(1)
            reader.u(1) // direct_8x8
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (reader.u(1) == 1) {
                cropLeft = reader.ue()
                cropRight = reader.ue()
                cropTop = reader.ue()
                cropBottom = reader.ue()
            }
            val width = (widthMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * 2
            val height = (2 - frameMbsOnly) * (heightMapMinus1 + 1) * 16 -
                (cropTop + cropBottom) * 2 * (2 - frameMbsOnly)
            width to height
        }.getOrNull()
    }

    private fun removeEmulationPrevention(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(data.size)
        var zeros = 0
        for (byte in data) {
            if (zeros >= 2 && byte.toInt() == 3) {
                zeros = 0
                continue
            }
            output.write(byte.toInt())
            zeros = if (byte.toInt() == 0) zeros + 1 else 0
        }
        return output.toByteArray()
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPosition = 0

        fun u(count: Int): Int {
            var value = 0
            repeat(count) {
                val byte = data[bitPosition / 8].toInt() and 0xff
                val bit = (byte shr (7 - bitPosition % 8)) and 1
                value = (value shl 1) or bit
                bitPosition++
            }
            return value
        }

        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) zeros++
            return (1 shl zeros) - 1 + if (zeros == 0) 0 else u(zeros)
        }

        fun se(): Int {
            val code = ue()
            return if (code % 2 == 0) -(code / 2) else (code + 1) / 2
        }
    }

    companion object {
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private val CLIENT = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        private fun readFully(input: InputStream, size: Int): ByteArray {
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val read = input.read(bytes, offset, size - offset)
                if (read < 0) throw EOFException("直播流已结束")
                offset += read
            }
            return bytes
        }

        private fun skipFully(input: InputStream, size: Long) {
            var remaining = size
            val buffer = ByteArray(8192)
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw EOFException("直播流已结束")
                remaining -= read
            }
        }

        private fun readU16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)

        private fun readU24(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xff) shl 16) or
                ((data[offset + 1].toInt() and 0xff) shl 8) or
                (data[offset + 2].toInt() and 0xff)

        private fun readI24(data: ByteArray, offset: Int): Int {
            val value = readU24(data, offset)
            return if (value and 0x800000 != 0) value - 0x1000000 else value
        }

        private fun readU32(data: ByteArray, offset: Int): Long =
            ((data[offset].toLong() and 0xff) shl 24) or
                ((data[offset + 1].toLong() and 0xff) shl 16) or
                ((data[offset + 2].toLong() and 0xff) shl 8) or
                (data[offset + 3].toLong() and 0xff)
    }
}
