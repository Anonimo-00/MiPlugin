package com.anonimo00.autogestor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.Toast

/**
 * Ajustes del plugin (se abren desde el engranaje del plugin en CloudStream).
 *
 * Dos reglas configurables por separado, cada una con su opcion de
 * desactivar:
 *
 *  - **Borrado de vistos**: al instante tras verlo, o conservando los ultimos
 *    N (para poder volver atras si se pierden en la historia).
 *  - **Predescarga**: cuantos episodios siguientes encolar automaticamente
 *    (1-3) mientras se ve el actual.
 */
object SettingsScreen {

    private val DELETE_OPTIONS = listOf(
        "Desactivado",
        "Al instante tras verlo",
        "Conservar el ultimo visto",
        "Conservar los 2 ultimos vistos",
    )
    private val DELETE_VALUES = listOf(-1, 0, 1, 2)

    private val PREDL_OPTIONS = listOf(
        "Desactivada",
        "1 episodio siguiente",
        "2 episodios siguientes",
        "3 episodios siguientes",
    )
    private val PREDL_VALUES = listOf(0, 1, 2, 3)

    fun show(context: Context, settings: AutoSettings) {
        val activity = context as? Activity ?: run {
            Toast.makeText(context, "AutoGestor: abre esto desde la app", Toast.LENGTH_LONG).show()
            return
        }
        showMenu(activity, settings)
    }

    private fun showMenu(activity: Activity, settings: AutoSettings) {
        val resumen = buildString {
            append("Borrado de episodios vistos: ")
            append(AutoSettings.deleteLabel(settings.deleteKeep))
            append("\nPredescarga: ")
            append(AutoSettings.predlLabel(settings.predescarga))
            append("\n\n")
            append("El borrado se aplica al terminar un episodio y funciona ")
            append("sin internet. La predescarga solo se lanza con conexion ")
            append("y nunca repite lo que ya esta descargado o en cola.\n\n")
            append("Episodios vistos anotados: ")
            append(settings.vistos().size)
        }
        AlertDialog.Builder(activity)
            .setTitle("AutoGestor")
            .setMessage(resumen)
            .setItems(
                arrayOf(
                    "Configurar borrado...",
                    "Configurar predescarga...",
                    "Olvidar el historial de vistos",
                    "Cerrar",
                ),
            ) { _, which ->
                when (which) {
                    0 -> choose(
                        activity = activity,
                        title = "Borrar episodios vistos",
                        options = DELETE_OPTIONS,
                        values = DELETE_VALUES,
                        current = settings.deleteKeep,
                    ) { value ->
                        settings.deleteKeep = value
                        showMenu(activity, settings)
                    }

                    1 -> choose(
                        activity = activity,
                        title = "Predescargar siguientes episodios",
                        options = PREDL_OPTIONS,
                        values = PREDL_VALUES,
                        current = settings.predescarga,
                    ) { value ->
                        settings.predescarga = value
                        showMenu(activity, settings)
                    }

                    2 -> {
                        settings.limpiarVistos()
                        Toast.makeText(
                            activity,
                            "Historial de vistos olvidado",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun choose(
        activity: Activity,
        title: String,
        options: List<String>,
        values: List<Int>,
        current: Int,
        onPicked: (Int) -> Unit,
    ) {
        val checked = values.indexOf(current).takeIf { it >= 0 } ?: 0
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), checked) { dialog, which ->
                onPicked(values[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
