package com.anonimo00.hdfull

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HdfullFormsTest {
    @Test
    fun loginFormEncodesEveryValueExactlyOnce() {
        val form = HdfullForms.login(
            user = "correo+uno@example.com",
            password = "clave + 100% á ñ",
            csrf = "sid:a+b;c=d",
        )

        val encoded = Buffer().also { form.writeTo(it) }.readUtf8()
        assertEquals(
            "username=correo%2Buno%40example.com&password=clave+%2B+100%25+%C3%A1+%C3%B1&" +
                "action=login&__csrf_magic=sid%3Aa%2Bb%3Bc%3Dd",
            encoded,
        )
        assertFalse("el @ no debe codificarse dos veces", encoded.contains("%2540"))
        assertFalse("el + no debe codificarse dos veces", encoded.contains("%252B"))
        assertTrue("el + literal del CSRF debe ir como %2B", encoded.contains("sid%3Aa%2Bb"))
    }

    @Test
    fun searchFormKeepsQueryAndCsrfUnescapedBeforeFormEncoding() {
        val form = HdfullForms.search(
            query = "100% Wolf + ñ",
            csrf = "sid:abc+123,456;ip:1,2",
        )

        val encoded = Buffer().also { form.writeTo(it) }.readUtf8()
        assertEquals(
            "__csrf_magic=sid%3Aabc%2B123%2C456%3Bip%3A1%2C2&menu=search&" +
                "query=100%25+Wolf+%2B+%C3%B1",
            encoded,
        )
        assertFalse(encoded.contains("%2525"))
        assertFalse(encoded.contains("%252B"))
    }
}
