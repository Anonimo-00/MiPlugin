package com.anonimo00.hdfull

import org.jsoup.Jsoup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HdfullPaginationTest {
    @Test
    fun detectsPathAndQueryPagination() {
        val path = Jsoup.parse(
            """<div class="row-pages-wrapper"><a href="/buscar/1">1</a><a href="/buscar/2">2</a></div>""",
        )
        val query = Jsoup.parse(
            """<ul class="pagination"><li><a href="/buscar?page=3">3</a></li></ul>""",
        )

        assertTrue(HdfullPagination.hasNextPage(path, 1))
        assertTrue(HdfullPagination.hasNextPage(query, 1))
        assertFalse(HdfullPagination.hasNextPage(query, 3))
    }

    @Test
    fun relNextIsEnoughToAdvertiseAnotherPage() {
        val document = Jsoup.parse(
            """<a rel="next" href="/buscar?pagina=2">Siguiente</a>""",
        )

        assertTrue(HdfullPagination.hasNextPage(document, 1))
    }
}
