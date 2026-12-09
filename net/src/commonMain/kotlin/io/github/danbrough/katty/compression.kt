package io.github.danbrough.katty

import korlibs.io.compression.compress
import korlibs.io.compression.deflate.Deflate
import korlibs.io.compression.uncompress
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.modules.SerializersModule

class CompressedBinaryFormat(
  val format: BinaryFormat, val defaultMinCompressBytes: Int = DEFAULT_MIN_COMPRESSED_SIZE
) :
  BinaryFormat {
  companion object {
    const val DEFAULT_MIN_COMPRESSED_SIZE = 256
    const val FLAG_RAW: Byte = 0x00
    const val FLAG_DEFLATE: Byte = 0x01
  }

  fun compress(bytes: ByteArray, minCompressBytes: Int = defaultMinCompressBytes): ByteArray {
    if (bytes.size >= minCompressBytes) {
      val compressed = bytes.compress(Deflate)
      // Only use compressed bytes if they are strictly smaller than raw CBOR
      if (compressed.size < bytes.size) {
        return ByteArray(compressed.size + 1).apply {
          this[0] = FLAG_DEFLATE
          compressed.copyInto(this, destinationOffset = 1)
        }
      }
    }

    return ByteArray(bytes.size + 1).apply {
      this[0] = FLAG_RAW
      bytes.copyInto(this, destinationOffset = 1)
    }
  }


  fun decompress(packet: ByteArray): ByteArray {
    require(packet.isNotEmpty()) { "Empty binary frame received" }
    val flag = packet[0]
    val payload = packet.copyOfRange(1, packet.size)

    return when (flag) {
      FLAG_RAW -> payload
      FLAG_DEFLATE -> payload.uncompress(Deflate)
      else -> throw IllegalArgumentException("Unknown compression flag: $flag")
    }
  }

  /**
   * Serializes [value] to CBOR and prepends a 1-byte compression flag.
   * Compresses only when the CBOR payload meets [minCompressBytes] AND actually shrinks.
   */
  inline fun <reified T> encode(
    value: T, minCompressBytes: Int = defaultMinCompressBytes
  ): ByteArray = compress(format.encodeToByteArray<T>(value), minCompressBytes)


  /**
   * Reads the 1-byte header, decompresses if needed, and decodes the CBOR payload.
   */
  inline fun <reified T> decode(packet: ByteArray): T =
    format.decodeFromByteArray(decompress(packet))


  override fun <T> encodeToByteArray(
    serializer: SerializationStrategy<T>, value: T
  ): ByteArray = compress(format.encodeToByteArray(serializer, value), defaultMinCompressBytes)


  override fun <T> decodeFromByteArray(
    deserializer: DeserializationStrategy<T>, bytes: ByteArray
  ): T =
    format.decodeFromByteArray<T>(deserializer, decompress(bytes))


  override val serializersModule: SerializersModule = format.serializersModule

}


fun BinaryFormat.compressed(minCompressBytes: Int = CompressedBinaryFormat.DEFAULT_MIN_COMPRESSED_SIZE): BinaryFormat =
  CompressedBinaryFormat(this, minCompressBytes)