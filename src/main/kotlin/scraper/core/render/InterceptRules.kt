package scraper.core.render

import scraper.core.parse.Links

/** How the renderer treats a request made by a page (fetching: Render request interception). */
enum class Intercept { CONTINUE, BLOCK, CHECK_ROBOTS }

object InterceptRules {
    private val BLOCKED_TYPES = setOf("Image", "Media", "Font", "Stylesheet")

    fun classify(resourceType: String, url: String, pageUrl: String): Intercept = when {
        url.startsWith("data:") || url.startsWith("blob:") -> Intercept.CONTINUE
        !(url.startsWith("http://") || url.startsWith("https://")) -> Intercept.BLOCK
        resourceType in BLOCKED_TYPES -> Intercept.BLOCK
        resourceType == "Document" ->
            if (Links.stripFragment(url) == Links.stripFragment(pageUrl)) Intercept.CONTINUE else Intercept.BLOCK
        else -> Intercept.CHECK_ROBOTS
    }
}
