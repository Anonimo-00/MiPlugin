package com.anonimo00.hdfull

import okhttp3.FormBody

/**
 * Formularios de HDFull.
 *
 * NiceHttp codifica otra vez los valores cuando recibe un mapa `data`. Por eso
 * los formularios se construyen con [FormBody]: cada campo se codifica una
 * sola vez y los tokens CSRF, que contienen `+`, `:`, `;` y `=`, llegan al
 * servidor sin alteraciones.
 */
internal object HdfullForms {
    fun login(user: String, password: String, csrf: String): FormBody =
        FormBody.Builder()
            .add("username", user)
            .add("password", password)
            .add("action", "login")
            .add("__csrf_magic", csrf)
            .build()

    fun search(query: String, csrf: String): FormBody =
        FormBody.Builder()
            .add("__csrf_magic", csrf)
            .add("menu", "search")
            .add("query", query)
            .build()
}
