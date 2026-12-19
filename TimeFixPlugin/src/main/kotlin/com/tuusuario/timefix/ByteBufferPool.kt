package com.tuusuario.timefix

import java.nio.ByteBuffer
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Pool de buffers para las copias del remux.
 *
 * `MediaMuxer.writeSampleData` no copia el buffer: lo usa en el momento, asi
 * que hace falta uno por remux. En vez de crear uno nuevo cada vez (y dejar
 * que el recolector tarde en liberar, con archivos de varios gigabytes), se
 * recuperan de aqui.
 *
 * Los buffers en uso se identifican por identidad, no por tamano. Asi dos
 * remux simultaneos que piden el mismo numero de bytes nunca reciben el mismo
 * buffer.
 */
object ByteBufferPool {

    /** Buffers libres, agrupados por capacidad. */
    private val available = HashMap<Int, ArrayDeque<ByteBuffer>>()

    /** Buffers actualmente prestados (comparacion por identidad). */
    private val leased: MutableSet<ByteBuffer> =
        Collections.newSetFromMap(IdentityHashMap<ByteBuffer, Boolean>())

    /**
     * Pide un buffer de [size] bytes.
     *
     * Si hay uno del mismo tamano libre, se reutiliza; si no, se crea uno
     * nuevo.
     */
    @Synchronized
    fun acquire(size: Int): ByteBuffer {
        require(size > 0) { "el buffer debe tener al menos un byte" }
        val buffer = available[size]?.removeLastOrNull()
        if (buffer != null) {
            leased += buffer
            buffer.clear()
            return buffer
        }
        val created = ByteBuffer.allocateDirect(size)
        leased += created
        return created
    }

    /** Devuelve el buffer al pool. */
    @Synchronized
    fun release(buffer: ByteBuffer) {
        if (!leased.remove(buffer)) return
        buffer.clear()
        available.getOrPut(buffer.capacity()) { ArrayDeque() }.addLast(buffer)
    }

    /** Libera todos los buffers. */
    @Synchronized
    fun clear() {
        available.clear()
        leased.clear()
    }
}
