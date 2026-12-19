package com.tuusuario.timefix

/**
 * Identifica el contenedor real de un archivo por sus bytes iniciales.
 *
 * La extension no es fiable: CloudStream puede guardar un MPEG-TS como `.mp4`
 * y algunos extractores anteponen una imagen PNG a la descarga. Esta clase no
 * usa Android, por lo que la deteccion se puede probar en la JVM.
 */
object ContainerSniffer {

    /** Tamano de un paquete MPEG-TS. */
    const val MPEG_TS_PACKET_SIZE = 188

    /** Numero de sincronismos consecutivos exigidos para reconocer un TS. */
    private const val REQUIRED_TS_PACKETS = 8

    /** Firma PNG completa. */
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /** Firma EBML usada por Matroska y WebM. */
    private val MATROSKA_SIGNATURE = byteArrayOf(
        0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(),
    )

    /** Tipo de contenedor encontrado. */
    enum class Kind {
        /** MP4 normal, con indice `moov`. */
        MPEG_4,

        /** MP4 fragmentado sin el segmento de inicializacion completo. */
        FRAGMENTED_MPEG_4,

        /** Matroska/WebM (EBML). */
        MATROSKA,

        /** MPEG-TS desde el primer byte. */
        MPEG_TS,

        /** PNG seguido de MPEG-TS. */
        PNG_MPEG_TS,

        /** Contenedor que no se puede clasificar de forma segura. */
        UNKNOWN,
    }

    /** Informacion del contenedor y de la carga multimedia real. */
    data class Container(
        val kind: Kind,
        /** Offset del primer byte del flujo multimedia. */
        val payloadOffset: Long,
        /** Longitud de la carga multimedia. */
        val payloadLength: Long,
        /** true si se ha encontrado una caja `moov` de nivel superior. */
        val hasMovieBox: Boolean,
    )

    /**
     * Clasifica [header] sin interpretar su contenido completo.
     *
     * @param header primeros bytes del archivo; debe incluir al menos unos
     *   cuantos kilobytes para reconocer de forma fiable un MPEG-TS.
     * @param totalLength longitud total del archivo.
     */
    fun sniff(header: ByteArray, totalLength: Long): Container {
        if (startsWith(header, MATROSKA_SIGNATURE)) {
            return Container(
                kind = Kind.MATROSKA,
                payloadOffset = 0L,
                payloadLength = totalLength.coerceAtLeast(0L),
                hasMovieBox = false,
            )
        }

        val iso = inspectIsoBaseMedia(header, totalLength)
        if (iso != null) return iso

        // Si hay una imagen PNG completa, el flujo multimedia tiene que
        // empezar despues de ella. Buscar desde el final de la imagen evita
        // confundir un byte 0x47 de los datos PNG con un paquete MPEG-TS.
        val pngEnd = pngEndOffset(header)
        val tsOffset = findMpegTsOffset(header, pngEnd?.toInt() ?: 0)
        if (tsOffset == null) {
            return Container(
                kind = Kind.UNKNOWN,
                payloadOffset = 0L,
                payloadLength = totalLength.coerceAtLeast(0L),
                hasMovieBox = false,
            )
        }

        val kind = if (
            tsOffset > 0L &&
            pngEnd != null &&
            tsOffset >= pngEnd
        ) {
            Kind.PNG_MPEG_TS
        } else if (tsOffset == 0L) {
            Kind.MPEG_TS
        } else {
            // Un TS con otro prefijo se sigue repairing, pero se informa como
            // MPEG-TS para que el registro indique claramente el offset usado.
            Kind.MPEG_TS
        }

        return Container(
            kind = kind,
            payloadOffset = tsOffset,
            payloadLength = (totalLength - tsOffset).coerceAtLeast(0L),
            hasMovieBox = false,
        )
    }

    /** Examina las cajas de nivel superior de un contenedor ISO-BMFF. */
    private fun inspectIsoBaseMedia(header: ByteArray, totalLength: Long): Container? {
        if (header.size < 8) return null
        val firstType = ascii(header, 4, 4) ?: return null
        if (firstType !in ISO_BOX_TYPES) return null

        var position = 0
        var hasMovieBox = firstType == "moov"
        var hasMovieFragment = false
        var boxes = 0

        while (position + 8 <= header.size && boxes < 256) {
            val type = ascii(header, position + 4, 4) ?: break
            if (type !in ISO_BOX_TYPES) break
            hasMovieBox = hasMovieBox || type == "moov"
            hasMovieFragment = hasMovieFragment || type == "moof"

            val shortSize = readUInt32(header, position) ?: break
            val headerSize = when {
                shortSize == 1L -> 16L
                else -> 8L
            }
            val boxSize = when {
                shortSize == 1L -> readUInt64(header, position + 8) ?: break
                shortSize == 0L -> break
                else -> shortSize
            }
            if (boxSize < headerSize) break
            val nextPosition = position.toLong() + boxSize
            if (nextPosition > header.size) break
            position = nextPosition.toInt()
            boxes++
        }

        // `styp` y `moof` identifican un segmento fMP4. Sin `moov`, este
        // archivo no es reproducible por si solo: falta la inicializacion que
        // normalmente entrega `#EXT-X-MAP`.
        //
        // Un MP4 normal empieza por `ftyp` y puede tener el `moov` al final,
        // fuera de la cabecera leida. Por eso la presencia de `mdat` no
        // significa que sea fMP4 y `ftyp` no se clasifica como fragmentado.
        val fragmented = firstType == "styp" || hasMovieFragment
        val kind = when {
            hasMovieBox -> Kind.MPEG_4
            fragmented -> Kind.FRAGMENTED_MPEG_4
            firstType == "ftyp" -> Kind.MPEG_4
            else -> Kind.UNKNOWN
        }
        return Container(
            kind = kind,
            payloadOffset = 0L,
            payloadLength = totalLength.coerceAtLeast(0L),
            hasMovieBox = hasMovieBox,
        )
    }

    /** Busca el comienzo de una secuencia MPEG-TS sincronizada. */
    private fun findMpegTsOffset(header: ByteArray, searchFrom: Int = 0): Long? {
        val minimumSize = REQUIRED_TS_PACKETS * MPEG_TS_PACKET_SIZE
        if (header.size < minimumSize) return null

        val firstCandidate = searchFrom.coerceAtLeast(0)
        val lastCandidate = header.size - minimumSize
        if (firstCandidate > lastCandidate) return null
        for (candidate in firstCandidate..lastCandidate) {
            if (header[candidate].toInt() and 0xFF != 0x47) continue
            var valid = true
            for (packet in 1 until REQUIRED_TS_PACKETS) {
                val index = candidate + packet * MPEG_TS_PACKET_SIZE
                if (header[index].toInt() and 0xFF != 0x47) {
                    valid = false
                    break
                }
            }
            if (valid) return candidate.toLong()
        }
        return null
    }

    /** Devuelve el primer byte posterior a la imagen PNG, si es completa. */
    private fun pngEndOffset(header: ByteArray): Long? {
        if (header.size < PNG_SIGNATURE.size) return null
        for (index in PNG_SIGNATURE.indices) {
            if (header[index] != PNG_SIGNATURE[index]) return null
        }

        var position = PNG_SIGNATURE.size
        while (position + 12 <= header.size) {
            val length = readUInt32(header, position) ?: return null
            if (length > Int.MAX_VALUE) return null
            val chunkEnd = position + 12L + length
            if (chunkEnd > header.size) return null
            val type = ascii(header, position + 4, 4) ?: return null
            if (type == "IEND") return chunkEnd
            position = chunkEnd.toInt()
        }
        return null
    }

    /** true si los bytes empiezan por la firma indicada. */
    private fun startsWith(bytes: ByteArray, signature: ByteArray): Boolean {
        if (bytes.size < signature.size) return false
        for (index in signature.indices) {
            if (bytes[index] != signature[index]) return false
        }
        return true
    }

    /** Lee un entero de 32 bits big-endian. */
    private fun readUInt32(bytes: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset + 4 > bytes.size) return null
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    /** Lee un entero de 64 bits big-endian. */
    private fun readUInt64(bytes: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset + 8 > bytes.size) return null
        var value = 0L
        for (index in 0 until 8) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }

    /** Lee cuatro caracteres ASCII. */
    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String? {
        if (offset < 0 || offset + length > bytes.size) return null
        val chars = CharArray(length)
        for (index in 0 until length) {
            val value = bytes[offset + index].toInt() and 0xFF
            if (value !in 32..126) return null
            chars[index] = value.toChar()
        }
        return String(chars)
    }

    /** Cajas ISO-BMFF que pueden delimitar un archivo o un segmento fMP4. */
    private val ISO_BOX_TYPES = setOf(
        "ftyp", "styp", "moov", "moof", "mdat", "free", "skip", "sidx", "emsg",
    )
}
