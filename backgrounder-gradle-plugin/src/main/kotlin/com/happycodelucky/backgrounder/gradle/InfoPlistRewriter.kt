package com.happycodelucky.backgrounder.gradle

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Validate structure with an XML parser. Splice only the selected array to preserve unrelated Xcode formatting. */
internal object InfoPlistRewriter {
    const val KEY: String = "BGTaskSchedulerPermittedIdentifiers"

    private fun children(element: Element): List<Element> =
        (0 until element.childNodes.length).mapNotNull { element.childNodes.item(it) as? Element }

    private fun parse(plist: String): Element {
        require(!plist.startsWith("bplist")) { "Binary Info.plist is unsupported. Convert it to XML with plutil first." }
        val factory =
            DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                isExpandEntityReferences = false
            }
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(plist)))
        require(doc.doctype?.internalSubset == null) { "Internal XML declarations are unsupported" }
        val root = doc.documentElement
        val dict = children(root).singleOrNull()
        require(root.tagName == "plist" && dict?.tagName == "dict") { "Expected a plist with one root dictionary" }
        return requireNotNull(dict)
    }

    private fun target(dict: Element): Element? {
        val entries = children(dict)
        require(entries.size % 2 == 0) { "Missing plist dictionary value" }
        val pairs = entries.chunked(2)
        require(pairs.all { it.first().tagName == "key" }) { "Expected plist dictionary keys" }
        val matches = pairs.filter { it.first().textContent.trim() == KEY }
        require(matches.size <= 1) { "Duplicate $KEY keys" }
        val value = matches.singleOrNull()?.last() ?: return null
        require(value.tagName == "array" && children(value).all { it.tagName == "string" }) { "$KEY must be a string array" }
        return value
    }

    fun identifiers(plist: String): Set<String> = target(parse(plist))?.let { children(it).map(Element::getTextContent).toSet() }.orEmpty()

    // Mask non-elements while retaining character offsets, including on CRLF input.
    private val nonElements = Regex("""<!--.*?-->|<\?.*?\?>|<!\[CDATA\[.*?]]>""", RegexOption.DOT_MATCHES_ALL)

    fun rewrite(
        plist: String,
        ids: Collection<String>,
    ): String {
        val dict = parse(plist)
        val existing = target(dict)
        val masked = nonElements.replace(plist) { " ".repeat(it.value.length) }
        val newline = if ("\r\n" in plist) "\r\n" else "\n"
        val unit = unitFor(plist, "")
        val sorted = ids.toSortedSet()
        val updated =
            if (existing != null) {
                val arrays = dict.ownerDocument.getElementsByTagName("array")
                val ordinal = (0 until arrays.length).first { arrays.item(it) === existing }
                val openings = Regex("""<array\s*/?>""").findAll(masked).toList()
                require(openings.size == arrays.length) { "Unsupported XML array markup" }
                val open = openings[ordinal]
                val start = open.range.first
                val end =
                    if (open.value.endsWith("/>")) {
                        open.range.last + 1
                    } else {
                        requireNotNull(Regex("""</array\s*>""").find(masked, start)).range.last + 1
                    }
                val indent = plist.substring(0, start).substringAfterLast('\n').takeWhile { it == ' ' || it == '\t' }
                val array = render(indent, unit, sorted).substringAfter('\n').removePrefix(indent).replace("\n", newline)
                plist.replaceRange(start, end, array)
            } else {
                val open = requireNotNull(Regex("""<dict\s*/?>""").find(masked))
                val indent = plist.substring(0, open.range.first).substringAfterLast('\n').takeWhile { it == ' ' || it == '\t' }
                val block = render(indent + unit, unit, sorted).replace("\n", newline) + newline
                if (open.value.endsWith("/>")) {
                    plist.replaceRange(open.range, "<dict>$newline$block$indent</dict>")
                } else {
                    val close = masked.lastIndexOf("</dict>")
                    require(close >= 0) { "Missing root dictionary closing tag" }
                    val line = plist.lastIndexOf('\n', close - 1) + 1
                    if (plist.substring(line, close).isBlank()) {
                        plist.replaceRange(line, line, block)
                    } else {
                        plist.replaceRange(close, close, newline + block + indent)
                    }
                }
            }
        check(identifiers(updated) == sorted) { "Could not verify the rewritten root dictionary" }
        return updated
    }

    private fun render(
        indent: String,
        unit: String,
        ids: Collection<String>,
    ): String =
        buildString {
            append(indent).append("<key>").append(KEY).append("</key>\n")
            if (ids.isEmpty()) {
                append(indent).append("<array/>")
                return@buildString
            }
            append(indent).append("<array>\n")
            ids.forEach {
                append(indent)
                    .append(unit)
                    .append("<string>")
                    .append(escape(it))
                    .append("</string>\n")
            }
            append(indent).append("</array>")
        }

    /** Tabs if the file indents with tabs (Xcode's default), else one level of spaces. */
    private fun unitFor(
        plist: String,
        indent: String,
    ): String {
        if (indent.contains('\t') || plist.contains("\n\t")) return "\t"
        val firstKeyIndent =
            Regex("""^([ ]+)<key>""", RegexOption.MULTILINE)
                .find(plist)
                ?.groupValues
                ?.get(1)
        return firstKeyIndent ?: "    "
    }

    private fun escape(s: String): String =
        buildString(s.length) {
            s.forEach { c ->
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(c)
                }
            }
        }
}
