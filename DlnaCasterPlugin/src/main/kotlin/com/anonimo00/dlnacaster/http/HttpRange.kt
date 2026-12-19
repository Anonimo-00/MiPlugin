package com.anonimo00.dlnacaster.http

/**
 * Resultado de interpretar una cabecera `Range` HTTP de un solo intervalo.
 */
internal sealed class HttpRange {

    /** Intervalo valido que se puede servir con HTTP 206. */
    data class Satisfiable(val start: Long, val end: Long) : HttpRange()

    /** El intervalo es valido, pero queda fuera de la representacion. */
    data object Unsatisfiable : HttpRange()

    /**
     * La cabecera no se puede o no se quiere aplicar. Se ignora y se sirve la
     * representacion completa con HTTP 200.
     */
    data object Ignore : HttpRange()

    companion object {

        /**
         * Interpreta `Range: bytes=...`.
         *
         * Se acepta un unico intervalo. Las unidades desconocidas, los
         * intervalos multiples y la sintaxis invalida se ignoran, como
         * permite HTTP. Un intervalo valido que empieza despues del final se
         * distingue para poder responder 416 en lugar de 200.
         */
        fun parse(header: String, total: Long): HttpRange {
            if (total <= 0L) return Ignore
            val separator = header.indexOf('=')
            if (separator <= 0) return Ignore
            val unit = header.substring(0, separator).trim()
            if (!unit.equals("bytes", ignoreCase = true)) return Ignore
            val value = header.substring(separator + 1).trim()
            if (value.isEmpty() || value.contains(',')) return Ignore

            val dash = value.indexOf('-')
            if (dash < 0 || dash != value.lastIndexOf('-')) return Ignore
            val rawStart = value.substring(0, dash).trim()
            val rawEnd = value.substring(dash + 1).trim()
            if (rawStart.isEmpty() && rawEnd.isEmpty()) return Ignore

            if (rawStart.isEmpty()) {
                // Ultimos bytes: `bytes=-500`.
                val suffix = rawEnd.toLongOrNull() ?: return Ignore
                if (suffix <= 0L) return Ignore
                val start = maxOf(0L, total - suffix)
                return Satisfiable(start, total - 1L)
            }

            val start = rawStart.toLongOrNull() ?: return Ignore
            if (start < 0L) return Ignore
            if (start >= total) return Unsatisfiable
            val end = if (rawEnd.isEmpty()) {
                total - 1L
            } else {
                rawEnd.toLongOrNull()?.takeIf { it >= start } ?: return Ignore
            }
            return Satisfiable(start, minOf(end, total - 1L))
        }
    }
}
