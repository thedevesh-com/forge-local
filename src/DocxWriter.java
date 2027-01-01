import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

/**
 * Turns the Markdown the agents write into a Word document: headings, paragraphs, lists, tables,
 * code blocks and bold, italic or code text. Mermaid diagrams are kept as their source text.
 */
final class DocxWriter {
    private static final Pattern INLINE = Pattern.compile("\\*\\*(.+?)\\*\\*|`([^`]+)`|(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?!\\*)");

    static void write(Path out, String markdown, String title, String author) throws IOException {
        StringBuilder body = new StringBuilder();
        String[] lines = markdown.replace("\r", "").split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i], t = line.strip();
            if (t.startsWith("```")) {
                String lang = t.substring(3).strip();
                List<String> code = new ArrayList<>();
                while (++i < lines.length && !lines[i].strip().startsWith("```")) code.add(lines[i]);
                if (lang.equals("mermaid"))
                    body.append(para("Caption", runs("Diagram source (Mermaid). Paste it into mermaid.live to see the picture.")));
                for (String c : code) body.append(para("Code", run(c.isEmpty() ? " " : c, false, false, false)));
                body.append(para(null, ""));
            } else if (t.startsWith("|") && i + 1 < lines.length && lines[i + 1].strip().matches("\\|?\\s*:?-{2,}.*")) {
                List<List<String>> rows = new ArrayList<>();
                rows.add(cells(t));
                i++; // separator row
                while (i + 1 < lines.length && lines[i + 1].strip().startsWith("|")) rows.add(cells(lines[++i].strip()));
                body.append(table(rows));
            } else if (t.matches("#{1,4}\\s+.*")) {
                int level = t.indexOf(' ');
                String style = switch (level) { case 1 -> "Title"; case 2 -> "Heading1"; case 3 -> "Heading2"; default -> "Heading3"; };
                body.append(para(style, runs(t.substring(level).strip())));
            } else if (t.matches("[-*+]\\s+.*") || t.matches("\\d+[.)]\\s+.*")) {
                int indent = (line.length() - line.stripLeading().length()) / 2;
                boolean numbered = Character.isDigit(t.charAt(0));
                String marker = numbered ? t.substring(0, t.indexOf(' ')) + " " : "•  ";
                String text = t.substring(t.indexOf(' ') + 1).strip();
                body.append("<w:p><w:pPr><w:pStyle w:val=\"ListParagraph\"/><w:ind w:left=\"")
                        .append(360 + 360 * Math.min(indent, 4)).append("\" w:hanging=\"360\"/></w:pPr>")
                        .append(run(marker, false, false, false)).append(runs(text)).append("</w:p>");
            } else if (t.startsWith(">")) {
                body.append(para("Quote", runs(t.replaceFirst("^>\\s?", ""))));
            } else if (t.matches("-{3,}|\\*{3,}|_{3,}")) {
                body.append("<w:p><w:pPr><w:pBdr><w:bottom w:val=\"single\" w:sz=\"6\" w:space=\"1\" w:color=\"BFBFBF\"/></w:pBdr></w:pPr></w:p>");
            } else if (!t.isEmpty()) {
                StringBuilder p = new StringBuilder(t);
                while (i + 1 < lines.length && continues(lines[i + 1])) p.append(' ').append(lines[++i].strip());
                body.append(para(null, runs(p.toString())));
            }
        }

        String document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"
                + body + "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
                + "<w:pgMar w:top=\"1247\" w:right=\"1134\" w:bottom=\"1247\" w:left=\"1134\" w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/>"
                + "</w:sectPr></w:body></w:document>";
        String now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
                <Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
                </Types>""");
        parts.put("_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>
                </Relationships>""");
        parts.put("word/_rels/document.xml.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
                </Relationships>""");
        parts.put("docProps/core.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + "<dc:title>" + esc(title) + "</dc:title><dc:creator>" + esc(author) + "</dc:creator>"
                + "<cp:lastModifiedBy>" + esc(author) + "</cp:lastModifiedBy>"
                + "<dcterms:created xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:created>"
                + "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:modified></cp:coreProperties>");
        parts.put("word/styles.xml", STYLES);
        parts.put("word/document.xml", document);
        try (var zip = new ZipOutputStream(Files.newOutputStream(out))) {
            for (var e : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue().strip().getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    /** A plain line that belongs to the same paragraph as the line before it. */
    private static boolean continues(String next) {
        String t = next.strip();
        return !t.isEmpty() && !t.startsWith("#") && !t.startsWith("|") && !t.startsWith("```") && !t.startsWith(">")
                && !t.matches("[-*+]\\s+.*") && !t.matches("\\d+[.)]\\s+.*") && !t.matches("-{3,}|\\*{3,}|_{3,}");
    }

    private static List<String> cells(String row) {
        String r = row.strip();
        if (r.startsWith("|")) r = r.substring(1);
        if (r.endsWith("|")) r = r.substring(0, r.length() - 1);
        List<String> out = new ArrayList<>();
        for (String c : r.split("(?<!\\\\)\\|", -1)) out.add(c.strip().replace("\\|", "|"));
        return out;
    }

    private static String table(List<List<String>> rows) {
        int cols = rows.stream().mapToInt(List::size).max().orElse(1);
        int width = 9638 / cols;
        StringBuilder b = new StringBuilder("<w:tbl><w:tblPr><w:tblStyle w:val=\"Grid\"/><w:tblW w:w=\"5000\" w:type=\"pct\"/></w:tblPr><w:tblGrid>");
        for (int c = 0; c < cols; c++) b.append("<w:gridCol w:w=\"").append(width).append("\"/>");
        b.append("</w:tblGrid>");
        for (int r = 0; r < rows.size(); r++) {
            b.append("<w:tr>").append(r == 0 ? "<w:trPr><w:tblHeader/></w:trPr>" : "");
            for (int c = 0; c < cols; c++) {
                String text = c < rows.get(r).size() ? rows.get(r).get(c) : "";
                b.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(width).append("\" w:type=\"dxa\"/>")
                        .append(r == 0 ? "<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"DCE6F2\"/>" : "")
                        .append("</w:tcPr><w:p><w:pPr><w:spacing w:before=\"40\" w:after=\"40\"/></w:pPr>")
                        .append(r == 0 ? run(text.replace("**", ""), true, false, false) : runs(text)).append("</w:p></w:tc>");
            }
            b.append("</w:tr>");
        }
        return b.append("</w:tbl>").append(para(null, "")).toString();
    }

    private static String para(String style, String runs) {
        return "<w:p>" + (style == null ? "" : "<w:pPr><w:pStyle w:val=\"" + style + "\"/></w:pPr>") + runs + "</w:p>";
    }

    /** Text with **bold**, *italic* and `code` turned into formatted runs. */
    private static String runs(String text) {
        StringBuilder b = new StringBuilder();
        Matcher m = INLINE.matcher(text);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) b.append(run(text.substring(last, m.start()), false, false, false));
            if (m.group(1) != null) b.append(run(m.group(1), true, false, false));
            else if (m.group(2) != null) b.append(run(m.group(2), false, false, true));
            else b.append(run(m.group(3), false, true, false));
            last = m.end();
        }
        if (last < text.length()) b.append(run(text.substring(last), false, false, false));
        return b.toString();
    }

    private static String run(String text, boolean bold, boolean italic, boolean code) {
        String props = (bold ? "<w:b/>" : "") + (italic ? "<w:i/>" : "")
                + (code ? "<w:rFonts w:ascii=\"Menlo\" w:hAnsi=\"Menlo\" w:cs=\"Menlo\"/><w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"F2F2F2\"/>" : "");
        return "<w:r>" + (props.isEmpty() ? "" : "<w:rPr>" + props + "</w:rPr>")
                + "<w:t xml:space=\"preserve\">" + esc(text) + "</w:t></w:r>";
    }

    private static String esc(String s) {
        return s.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static final String STYLES = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
            <w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="Calibri" w:cs="Calibri"/>
            <w:sz w:val="22"/><w:szCs w:val="22"/><w:lang w:val="en-GB"/></w:rPr></w:rPrDefault>
            <w:pPrDefault><w:pPr><w:spacing w:after="120" w:line="276" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults>
            <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>
            <w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Title"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
            <w:pPr><w:spacing w:after="240"/><w:pBdr><w:bottom w:val="single" w:sz="8" w:space="4" w:color="2F5496"/></w:pBdr></w:pPr>
            <w:rPr><w:b/><w:color w:val="1F3864"/><w:sz w:val="44"/><w:szCs w:val="44"/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
            <w:pPr><w:keepNext/><w:spacing w:before="360" w:after="120"/><w:outlineLvl w:val="0"/></w:pPr>
            <w:rPr><w:b/><w:color w:val="2F5496"/><w:sz w:val="32"/><w:szCs w:val="32"/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
            <w:pPr><w:keepNext/><w:spacing w:before="240" w:after="80"/><w:outlineLvl w:val="1"/></w:pPr>
            <w:rPr><w:b/><w:color w:val="2F5496"/><w:sz w:val="26"/><w:szCs w:val="26"/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="Heading3"><w:name w:val="heading 3"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
            <w:pPr><w:keepNext/><w:spacing w:before="200" w:after="60"/><w:outlineLvl w:val="2"/></w:pPr>
            <w:rPr><w:b/><w:color w:val="404040"/><w:sz w:val="23"/><w:szCs w:val="23"/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="ListParagraph"><w:name w:val="List Paragraph"/><w:basedOn w:val="Normal"/>
            <w:pPr><w:spacing w:after="60"/></w:pPr></w:style>
            <w:style w:type="paragraph" w:styleId="Quote"><w:name w:val="Quote"/><w:basedOn w:val="Normal"/>
            <w:pPr><w:ind w:left="567"/><w:pBdr><w:left w:val="single" w:sz="12" w:space="8" w:color="BFBFBF"/></w:pBdr></w:pPr>
            <w:rPr><w:i/><w:color w:val="595959"/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="Code"><w:name w:val="Code"/><w:basedOn w:val="Normal"/>
            <w:pPr><w:spacing w:after="0" w:line="240" w:lineRule="auto"/><w:shd w:val="clear" w:color="auto" w:fill="F4F5F7"/><w:ind w:left="113" w:right="113"/></w:pPr>
            <w:rPr><w:rFonts w:ascii="Menlo" w:hAnsi="Menlo" w:cs="Menlo"/><w:sz w:val="17"/><w:szCs w:val="17"/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="Caption"><w:name w:val="caption"/><w:basedOn w:val="Normal"/>
            <w:pPr><w:spacing w:before="120" w:after="40"/></w:pPr><w:rPr><w:i/><w:color w:val="7F7F7F"/><w:sz w:val="18"/></w:rPr></w:style>
            <w:style w:type="table" w:styleId="Grid"><w:name w:val="Table Grid"/><w:tblPr><w:tblBorders>
            <w:top w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/><w:left w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/>
            <w:bottom w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/><w:right w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/>
            <w:insideH w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/><w:insideV w:val="single" w:sz="4" w:space="0" w:color="BFBFBF"/>
            </w:tblBorders><w:tblCellMar><w:left w:w="100" w:type="dxa"/><w:right w:w="100" w:type="dxa"/></w:tblCellMar></w:tblPr></w:style>
            </w:styles>""";
}
