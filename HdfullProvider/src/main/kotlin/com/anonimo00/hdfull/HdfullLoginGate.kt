package com.anonimo00.hdfull

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Resultado de esperar al login compartido. */
internal data class HdfullLoginResult(
    val value: String?,
    val owner: Boolean,
)

/**
 * Coordina un unico login concurrente.
 *
 * La primera peticion ejecuta [ownerBlock]; las demas esperan su resultado.
 * Todas tienen un limite de tiempo para que un dialogo perdido no deje una
 * corrutina colgada indefinidamente.
 */
internal class HdfullLoginGate(private val timeoutMs: Long) {
    private val mutex = Mutex()
    private var attempt: CompletableDeferred<String?>? = null

    suspend fun run(ownerBlock: suspend () -> String?): HdfullLoginResult {
        val (current, owner) = mutex.withLock {
            val existing = attempt
            if (existing != null) {
                existing to false
            } else {
                CompletableDeferred<String?>().also { attempt = it } to true
            }
        }

        if (!owner) {
            val value = withTimeoutOrNull(timeoutMs) { current.await() }
            return HdfullLoginResult(value, owner = false)
        }

        var value: String? = null
        try {
            value = withTimeoutOrNull(timeoutMs) { ownerBlock() }
            return HdfullLoginResult(value, owner = true)
        } finally {
            current.complete(value)
            mutex.withLock {
                if (attempt === current) attempt = null
            }
        }
    }

    fun cancel() {
        attempt?.complete(null)
    }
}
