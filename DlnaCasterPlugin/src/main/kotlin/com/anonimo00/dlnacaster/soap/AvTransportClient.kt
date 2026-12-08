package com.anonimo00.dlnacaster.soap

import android.util.Log
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente SOAP del servicio AVTransport: es lo que permite mandar al
 * televisor "reproduce esto", "pausa", "para" o "ve a este punto".
 */
object AvTransportClient {

    private const val TAG = "DlnaCaster"

    /** Tipo de servicio SOAP. */
    private const val SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    /**
     * Pone en cola un video (SetAVTransportURI).
     *
     * @param device televisor destino.
     * @param mediaUrl url http del video (la del servidor local).
     * @param title nombre del video.
     * @param subtitleUrl url del subtitulo (opcional).
     * @param mimeType tipo real del contenido (el televisor lo usa para saber
     *        que formato es: si no coincide, se niega a reproducirlo).
     */
    fun setUri(
        device: UpnpDevice,
        mediaUrl: String,
        title: String,
        subtitleUrl: String? = null,
        mimeType: String = "video/mp4",
    ): Boolean {
        val didl = didlLite(mediaUrl, title, subtitleUrl, mimeType)
        val body = envelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${escape(mediaUrl)}</CurrentURI>" +
                "<CurrentURIMetaData>${escape(didl)}</CurrentURIMetaData>",
        )
        return send(device, "SetAVTransportURI", body)
    }

    /** Empieza la reproduccion. */
    fun play(device: UpnpDevice): Boolean =
        send(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

    /** Pausa la reproduccion. */
    fun pause(device: UpnpDevice): Boolean =
        send(device, "Pause", "<InstanceID>0</InstanceID>")

    /** Para la reproduccion. */
    fun stop(device: UpnpDevice): Boolean =
        send(device, "Stop", "<InstanceID>0</InstanceID>")

    /**
     * Salta a un punto de la reproduccion.
     *
     * @param target tiempo en formato `h:mm:ss` (o `mm:ss`).
     */
    fun seek(device: UpnpDevice, target: String): Boolean =
        send(
            device,
            "Seek",
            "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${escape(target)}</Target>",
        )

    /** Metadatos DIDL-Lite que entiende el televisor. */
    private fun didlLite(
        mediaUrl: String,
        title: String,
        subtitleUrl: String?,
        mimeType: String,
    ): String {
        val subtitles = subtitleUrl?.let {
            "<sec:captionInfoEx sec:type=\"srt\">${escape(it)}</sec:captionInfoEx>"
        }.orEmpty()
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:sec=\"http://www.sec.co.kr/\">" +
            "<item id=\"0\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${escape(title)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${escape(mimeType)}:*\">${escape(mediaUrl)}</res>" +
            subtitles +
            "</item>" +
            "</DIDL-Lite>"
    }

    /** Envoltura SOAP de una accion. */
    private fun envelope(action: String, body: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:$action xmlns:u=\"$SERVICE\">$body</u:$action>" +
            "</s:Body>" +
            "</s:Envelope>"

    /** Envia la peticion SOAP al controlURL del televisor. */
    private fun send(device: UpnpDevice, action: String, body: String): Boolean = runCatching {
        val connection = (URL(device.controlUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "$SERVICE#$action")
            setRequestProperty("Connection", "close")
        }
        try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { output: OutputStream -> output.write(bytes) }
            val code = connection.responseCode
            val response = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            val ok = code in 200..299
            Log.d(TAG, "SOAP $action -> $code ${if (!ok) response.take(200) else ""}")
            ok
        } finally {
            connection.disconnect()
        }
    }.onFailure {
        Log.w(TAG, "Fallo la orden SOAP $action: ${it.message}")
    }.getOrDefault(false)

    /** Escapa los caracteres especiales de XML. */
    private fun escape(value: String): String {
        val amp = 38.toChar()
        val quote = 34.toChar()
        val less = 60.toChar()
        val greater = 62.toChar()
        return value
            .replace(amp.toString(), "$amp" + "amp;")
            .replace(less.toString(), "$amp" + "lt;")
            .replace(greater.toString(), "$amp" + "gt;")
            .replace(quote.toString(), "$amp" + "quot;")
            .replace("'", "$amp" + "apos;")
    }
}
