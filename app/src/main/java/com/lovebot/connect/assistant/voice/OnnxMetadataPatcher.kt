package com.lovebot.connect.assistant.voice

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Pure-Kotlin ONNX protobuf (`ModelProto`) metadata reader and appender.
 *
 * Raw Piper checkpoints exported to Hugging Face omit `sherpa-onnx`'s custom `metadata_props`
 * (`sample_rate`, `n_speakers`, `language`, `comment="piper"`, `voice`, `has_espeak="1"`), which
 * `sherpa-onnx` v1.13.5 requires in `OfflineTtsVitsModel::Impl::Init()`.
 *
 * In protobuf3 wire format, `ModelProto.metadata_props` is `repeated StringStringEntryProto`
 * at field number 14 (wire type 2 = length-delimited, tag `0x72`). Appending missing field-14
 * records to a verified `ModelProto` stream is strictly valid protobuf and readable by ONNX Runtime.
 */
object OnnxMetadataPatcher {

    private const val MODEL_FIELD_METADATA_PROPS = 14
    private const val ENTRY_FIELD_KEY = 1
    private const val ENTRY_FIELD_VALUE = 2

    fun readMetadataProps(onnxFile: File): Map<String, String> {
        if (!onnxFile.isFile || onnxFile.length() == 0L) {
            throw IllegalArgumentException("ONNX file is missing or empty: ${onnxFile.name}")
        }
        val found = linkedMapOf<String, String>()
        BufferedInputStream(FileInputStream(onnxFile), 64 * 1024).use { input ->
            while (true) {
                val tag = readVarintOrNull(input) ?: break
                val fieldNumber = (tag ushr 3).toInt()
                val wireType = (tag and 0x07L).toInt()
                when (wireType) {
                    0 -> readVarint(input)
                    1 -> skipFully(input, 8L)
                    2 -> {
                        val len = readVarint(input)
                        if (len < 0L || len > Int.MAX_VALUE.toLong()) {
                            throw IllegalStateException("Corrupt ONNX protobuf length: $len")
                        }
                        if (fieldNumber == MODEL_FIELD_METADATA_PROPS) {
                            val entryBytes = readBytesFully(input, len.toInt())
                            parseStringEntry(entryBytes)?.let { (k, v) ->
                                found[k] = v
                            }
                        } else {
                            skipFully(input, len)
                        }
                    }
                    5 -> skipFully(input, 4L)
                    else -> throw IllegalStateException(
                        "Unsupported ONNX protobuf wireType=$wireType at field=$fieldNumber"
                    )
                }
            }
        }
        return found
    }

    fun ensurePiperMetadata(
        onnxFile: File,
        metadata: PiperOnnxMetadata,
        languageDisplay: String = "English"
    ) {
        val existing = readMetadataProps(onnxFile)
        val required = linkedMapOf(
            "model_type" to "vits",
            "version" to "1",
            "language" to languageDisplay.ifBlank { "English" },
            "voice" to metadata.espeakVoice.ifBlank { "en-us" },
            "has_espeak" to "1",
            "has_g2pw" to "0",
            "n_speakers" to metadata.numSpeakers.toString(),
            "sample_rate" to metadata.sampleRateHz.toString(),
            "comment" to "piper"
        )

        val toAppend = linkedMapOf<String, String>()
        for ((k, v) in required) {
            val current = existing[k]
            if (current.isNullOrBlank() || (k == "comment" && !current.contains("piper", ignoreCase = true))) {
                toAppend[k] = v
            }
        }
        if (toAppend.isEmpty()) return

        val encoded = encodeMetadataEntries(toAppend)
        FileOutputStream(onnxFile, true).use { out ->
            out.write(encoded)
            out.flush()
        }
    }

    internal fun encodeMetadataEntries(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((key, value) in entries) {
            val entryPayload = ByteArrayOutputStream()
            writeLengthDelimitedField(entryPayload, ENTRY_FIELD_KEY, key.toByteArray(Charsets.UTF_8))
            writeLengthDelimitedField(entryPayload, ENTRY_FIELD_VALUE, value.toByteArray(Charsets.UTF_8))
            writeLengthDelimitedField(out, MODEL_FIELD_METADATA_PROPS, entryPayload.toByteArray())
        }
        return out.toByteArray()
    }

    private fun parseStringEntry(bytes: ByteArray): Pair<String, String>? {
        val input = bytes.inputStream()
        var key: String? = null
        var value = ""
        while (true) {
            val tag = readVarintOrNull(input) ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> readVarint(input)
                1 -> skipFully(input, 8L)
                2 -> {
                    val len = readVarint(input).toInt()
                    val data = readBytesFully(input, len)
                    when (fieldNumber) {
                        ENTRY_FIELD_KEY -> key = data.toString(Charsets.UTF_8)
                        ENTRY_FIELD_VALUE -> value = data.toString(Charsets.UTF_8)
                    }
                }
                5 -> skipFully(input, 4L)
                else -> return null
            }
        }
        return key?.let { it to value }
    }

    private fun writeLengthDelimitedField(
        out: ByteArrayOutputStream,
        fieldNumber: Int,
        payload: ByteArray
    ) {
        writeVarint(out, ((fieldNumber shl 3) or 2).toLong())
        writeVarint(out, payload.size.toLong())
        out.write(payload)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }

    private fun readVarintOrNull(input: InputStream): Long? {
        val first = input.read()
        if (first == -1) return null
        if ((first and 0x80) == 0) return first.toLong()
        var result = (first and 0x7F).toLong()
        var shift = 7
        while (shift < 64) {
            val b = input.read()
            if (b == -1) throw EOFException("Truncated protobuf varint")
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw IllegalStateException("Malformed protobuf varint")
    }

    private fun readVarint(input: InputStream): Long {
        return readVarintOrNull(input) ?: throw EOFException("Unexpected EOF reading protobuf varint")
    }

    private fun readBytesFully(input: InputStream, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n <= 0) throw EOFException("Unexpected EOF reading $count bytes")
            offset += n
        }
        return buf
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val read = input.read(scratch, 0, toRead)
                if (read <= 0) throw EOFException("Unexpected EOF skipping $count bytes")
                remaining -= read
            }
        }
    }
}
