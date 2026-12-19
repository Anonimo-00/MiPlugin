package com.anonimo00.hdfull

import org.jsoup.nodes.Element

/** Deteccion de paginas de HDFull (URLs por ruta o por parametro `page`). */
internal object HdfullPagination {
    private val QUERY_PAGE_REGEX = Regex("""(?i)[?&](?:page|pagina|p)=(\d+)""")
    private val PATH_PAGE_REGEX = Regex("""/(\d+)(?:[/?#].*)?$""")

    fun hasNextPage(document: Element, currentPage: Int): Boolean {
        if (document.select("a[rel=next]").isNotEmpty()) return true

        val links = document.select(
            "div.row-pages-wrapper a[href], .pagination a[href], " +
                "ul.pagination a[href], a[href*='page='], a[href*='pagina=']",
        )
        if (links.any { link -> pageNumber(link) > currentPage }) return true

        return document.select("[data-page]").any { element ->
            element.attr("data-page").trim().toIntOrNull()?.let { it > currentPage } == true
        }
    }

    internal fun pageNumber(link: Element): Int {
        val href = link.attr("href").trim()
        QUERY_PAGE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        if (href.startsWith("http", ignoreCase = true) || href.startsWith("/")) {
            PATH_PAGE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return link.text().trim().toIntOrNull()
            ?: link.attr("data-page").trim().toIntOrNull()
            ?: 0
    }
}
