package com.anonimo00.hdfull

import android.content.Context
import android.security.KeyPairGeneratorSpec
import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/** Datos sensibles de HDFull guardados cifrados. */
internal data class HdfullSecureData(
    val user: String? = null,
    val password: String? = null,
    val session: String? = null,
    val csrf: String? = null,
)

/**
 * Almacen seguro para usuario, contrasena, cookie y token CSRF.
 *
 * Usa un sobre hibrido: AES-GCM protege cada valor y la clave AES se envuelve
 * con una clave RSA no exportable de Android Keystore. El archivo vive en
 * `noBackupFilesDir`, por lo que ni las credenciales ni el ciphertext entran en
 * los backups automaticos de la aplicacion.
 */
internal class HdfullSecureStore(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val lock = Any()
    private val secureFile = AtomicFile(File(appContext.noBackupFilesDir, STORE_FILE))
    private val secureRandom = SecureRandom()

    @Volatile
    private var cached: HdfullSecureData = HdfullSecureData()

    @Volatile
    private var cachedModified: Long = Long.MIN_VALUE

    @Volatile
    private var cacheLoaded = false

    fun read(): HdfullSecureData = synchronized(lock) {
        val modified = secureFile.baseFile.lastModified()
        if (cacheLoaded && cachedModified == modified) return cached

        if (!secureFile.baseFile.exists()) {
            cached = HdfullSecureData()
            cachedModified = modified
            cacheLoaded = true
            return cached
        }

        try {
            val root = JSONObject(secureFile.openRead().bufferedReader().use { it.readText() })
            cached = HdfullSecureData(
                user = root.optString("user").takeIf { it.isNotBlank() }?.let(::decrypt),
                password = root.optString("password").takeIf { it.isNotBlank() }?.let(::decrypt),
                session = root.optString("session").takeIf { it.isNotBlank() }?.let(::decrypt),
                csrf = root.optString("csrf").takeIf { it.isNotBlank() }?.let(::decrypt),
            )
            cachedModified = modified
            cacheLoaded = true
        } catch (error: Exception) {
            // Un backup restaurado, una clave invalidada o un archivo danado no
            // debe impedir abrir el proveedor. Se descarta solo este almacen.
            Log.w(TAG, "No se pudo leer el almacen seguro de HDFull: ${error.message}")
            discardCorruptStore()
        }
        cached
    }

    fun write(data: HdfullSecureData): Boolean = synchronized(lock) {
        val root = encryptedRoot(data)
        if (root == null) {
            Log.w(TAG, "No se pudo cifrar el almacen seguro de HDFull")
            return@synchronized false
        }

        try {
            var output = secureFile.startWrite()
            try {
                output.write(root.toString().toByteArray(StandardCharsets.UTF_8))
                output.fd.sync()
                secureFile.finishWrite(output)
            } catch (error: Exception) {
                secureFile.failWrite(output)
                throw error
            } finally {
                runCatching { output.close() }
            }

            cached = data.copy(
                user = data.user?.takeIf { it.isNotBlank() },
                password = data.password?.takeIf { it.isNotBlank() },
                session = data.session?.takeIf { it.isNotBlank() },
                csrf = data.csrf?.takeIf { it.isNotBlank() },
            )
            cachedModified = secureFile.baseFile.lastModified()
            cacheLoaded = true
            true
        } catch (error: Exception) {
            // Un fallo de disco no debe invalidar la clave que protege el
            // archivo anterior; solo fallan los intentos de cifrado.
            Log.w(TAG, "No se pudo guardar el almacen seguro de HDFull: ${error.message}")
            false
        }
    }

    fun clear() = synchronized(lock) {
        secureFile.delete()
        cached = HdfullSecureData()
        cachedModified = secureFile.baseFile.lastModified()
        cacheLoaded = true
    }

    private fun encryptedRoot(data: HdfullSecureData): JSONObject? {
        repeat(2) {
            try {
                val root = JSONObject()
                data.user?.takeIf { it.isNotBlank() }?.let { root.put("user", encrypt(it)) }
                data.password?.takeIf { it.isNotBlank() }?.let { root.put("password", encrypt(it)) }
                data.session?.takeIf { it.isNotBlank() }?.let { root.put("session", encrypt(it)) }
                data.csrf?.takeIf { it.isNotBlank() }?.let { root.put("csrf", encrypt(it)) }
                return root
            } catch (error: Exception) {
                // Una clave de Keystore invalidada se regenera y se reintenta una
                // vez. El contenido antiguo se sustituira al escribir.
                Log.w(TAG, "Se regenerara la clave cifrada de HDFull: ${error.message}")
                resetKey()
            }
        }
        return null
    }

    private fun encrypt(value: String): String {
        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val iv = ByteArray(GCM_IV_BYTES).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))

        val rsaCipher = Cipher.getInstance(RSA_TRANSFORMATION)
        rsaCipher.init(Cipher.ENCRYPT_MODE, rsaPublicKey())
        val wrappedKey = rsaCipher.doFinal(aesKey.encoded)

        return JSONObject()
            .put("v", 1)
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("key", Base64.encodeToString(wrappedKey, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .toString()
    }

    private fun decrypt(value: String): String {
        val envelope = JSONObject(value)
        require(envelope.optInt("v") == 1) { "Version de sobre cifrado no admitida" }
        val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
        val wrappedKey = Base64.decode(envelope.getString("key"), Base64.NO_WRAP)
        val ciphertext = Base64.decode(envelope.getString("data"), Base64.NO_WRAP)

        val rsaCipher = Cipher.getInstance(RSA_TRANSFORMATION)
        rsaCipher.init(Cipher.DECRYPT_MODE, rsaPrivateKey())
        val aesKey = SecretKeySpec(rsaCipher.doFinal(wrappedKey), "AES")

        val cipher = Cipher.getInstance(AES_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    }

    private fun rsaPublicKey() = rsaKeyPair().public

    private fun rsaPrivateKey() = rsaKeyPair().private

    private fun rsaKeyPair(): java.security.KeyPair {
        val keyStore = keyStore()
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) {
            return java.security.KeyPair(existing.certificate.publicKey, existing.privateKey)
        }

        val start = Date(System.currentTimeMillis() - DAY_MILLIS)
        val end = Date(System.currentTimeMillis() + KEY_VALIDITY_MILLIS)
        val spec = KeyPairGeneratorSpec.Builder(appContext)
            .setAlias(KEY_ALIAS)
            .setSubject(X500Principal("CN=HDFull credentials"))
            .setSerialNumber(BigInteger.ONE)
            .setStartDate(start)
            .setEndDate(end)
            .build()
        val generator = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore")
        generator.initialize(spec)
        return generator.generateKeyPair()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun discardCorruptStore() {
        runCatching { secureFile.delete() }
        cached = HdfullSecureData()
        cachedModified = secureFile.baseFile.lastModified()
        cacheLoaded = true
    }

    private fun resetKey() {
        runCatching { keyStore().deleteEntry(KEY_ALIAS) }
    }

    companion object {
        private const val TAG = "HDFull"
        private const val STORE_FILE = "hdfull-secure.json"
        private const val KEY_ALIAS = "hdfull_credentials_v1"
        private const val AES_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val RSA_TRANSFORMATION = "RSA/ECB/PKCS1Padding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val DAY_MILLIS = 24L * 60L * 60L * 1000L
        private const val KEY_VALIDITY_MILLIS = 25L * 365L * DAY_MILLIS
    }
}
