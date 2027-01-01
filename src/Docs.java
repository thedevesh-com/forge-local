import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.zip.*;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.*;

/** Reads .docx, .md and .txt, and writes a commented copy. The original is never changed. */
final class Docs {
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String REL_TYPE =
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments";
    private static final String CONTENT_TYPE =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml";

    record Note(int paragraph, String text) {}

    private final Path source;
    private final boolean docx;
    private final Map<String, byte[]> parts = new LinkedHashMap<>();
    private Document body;
    private final List<Element> elements = new ArrayList<>();
    final List<String> paragraphs = new ArrayList<>();

    Docs(Path source) throws Exception {
        this.source = source;
        String name = source.getFileName().toString().toLowerCase();
        docx = name.endsWith(".docx");
        if (!Files.isRegularFile(source)) throw new IOException("Not a file: " + source);
        if (docx) readDocx();
        else if (name.endsWith(".md") || name.endsWith(".txt")) {
            for (String block : Files.readString(source).split("\\R\\s*\\R"))
                if (!block.isBlank()) paragraphs.add(block.strip());
        } else throw new IOException("Use a .docx, .md or .txt file (export PDF or .doc to .docx): " + source);
        if (paragraphs.isEmpty()) throw new IOException("No text found in " + source);
    }

    private void readDocx() throws Exception {
        try (var zip = new ZipInputStream(Files.newInputStream(source))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) parts.put(e.getName(), zip.readAllBytes());
        }
        if (!parts.containsKey("word/document.xml")) throw new IOException("Not a Word document: " + source);
        body = xml(parts.get("word/document.xml"));
        NodeList all = body.getElementsByTagNameNS(W, "p");
        for (int i = 0; i < all.getLength(); i++) {
            Element p = (Element) all.item(i);
            if (inTextBox(p)) continue; // Word does not allow comments there
            StringBuilder text = new StringBuilder();
            collect(p, text);
            if (text.toString().isBlank()) continue;
            elements.add(p);
            paragraphs.add(text.toString().strip());
        }
    }

    private static boolean inTextBox(Node n) {
        for (Node a = n.getParentNode(); a != null; a = a.getParentNode())
            if ("txbxContent".equals(a.getLocalName())) return true;
        return false;
    }

    private static void collect(Node n, StringBuilder out) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNextSibling()) {
            if ("txbxContent".equals(c.getLocalName())) continue;
            if (W.equals(c.getNamespaceURI()) && "t".equals(c.getLocalName())) out.append(c.getTextContent());
            else if (W.equals(c.getNamespaceURI()) && "tab".equals(c.getLocalName())) out.append(' ');
            else collect(c, out);
        }
    }

    /** Writes the commented copy. Paragraph numbers start at 1. */
    Path write(Path dir, String author, List<Note> notes) throws Exception {
        String file = source.getFileName().toString();
        int dot = file.lastIndexOf('.');
        Path out = dir.resolve(file.substring(0, dot) + "-reviewed" + file.substring(dot));
        if (!docx) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < paragraphs.size(); i++) {
                b.append(paragraphs.get(i)).append("\n\n");
                for (Note n : notes)
                    if (n.paragraph() == i + 1)
                        b.append("> **").append(author).append(":** ").append(n.text().replace("\n", " ")).append("\n\n");
            }
            Files.writeString(out, b.toString());
            return out;
        }

        boolean existed = parts.containsKey("word/comments.xml");
        Document comments = xml(existed ? parts.get("word/comments.xml")
                : ("<w:comments xmlns:w=\"" + W + "\"/>").getBytes(StandardCharsets.UTF_8));
        int id = 0;
        NodeList old = comments.getElementsByTagNameNS(W, "comment");
        for (int i = 0; i < old.getLength(); i++)
            id = Math.max(id, Integer.parseInt(((Element) old.item(i)).getAttributeNS(W, "id")) + 1);

        for (Note note : notes) {
            Element p = elements.get(note.paragraph() - 1);
            String ref = String.valueOf(id++);
            Node first = p.getFirstChild();
            while (first != null && (!(first instanceof Element) || "pPr".equals(first.getLocalName())))
                first = first.getNextSibling();
            p.insertBefore(marker(body, "commentRangeStart", ref), first);
            p.appendChild(marker(body, "commentRangeEnd", ref));
            Element run = body.createElementNS(W, "w:r");
            run.appendChild(marker(body, "commentReference", ref));
            p.appendChild(run);

            Element c = marker(comments, "comment", ref);
            c.setAttributeNS(W, "w:author", author);
            c.setAttributeNS(W, "w:initials", author.substring(0, 1).toUpperCase());
            c.setAttributeNS(W, "w:date", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            for (String line : note.text().split("\\R")) {
                Element cp = comments.createElementNS(W, "w:p");
                Element cr = comments.createElementNS(W, "w:r");
                Element t = comments.createElementNS(W, "w:t");
                t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve");
                t.setTextContent(line.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", ""));
                cr.appendChild(t);
                cp.appendChild(cr);
                c.appendChild(cp);
            }
            comments.getDocumentElement().appendChild(c);
        }

        parts.put("word/document.xml", bytes(body));
        parts.put("word/comments.xml", bytes(comments));
        if (!existed) register();
        try (var zip = new ZipOutputStream(Files.newOutputStream(out))) {
            for (var e : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
            }
        }
        return out;
    }

    private static Element marker(Document d, String tag, String id) {
        Element e = d.createElementNS(W, "w:" + tag);
        e.setAttributeNS(W, "w:id", id);
        return e;
    }

    /** Tells Word about a newly added comments part. */
    private void register() throws Exception {
        Document rels = xml(parts.get("word/_rels/document.xml.rels"));
        Element r = rels.createElementNS(rels.getDocumentElement().getNamespaceURI(), "Relationship");
        r.setAttribute("Id", "rIdReviewComments");
        r.setAttribute("Type", REL_TYPE);
        r.setAttribute("Target", "comments.xml");
        rels.getDocumentElement().appendChild(r);
        parts.put("word/_rels/document.xml.rels", bytes(rels));

        Document types = xml(parts.get("[Content_Types].xml"));
        Element o = types.createElementNS(types.getDocumentElement().getNamespaceURI(), "Override");
        o.setAttribute("PartName", "/word/comments.xml");
        o.setAttribute("ContentType", CONTENT_TYPE);
        types.getDocumentElement().appendChild(o);
        parts.put("[Content_Types].xml", bytes(types));
    }

    private static Document xml(byte[] data) throws Exception {
        var f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(data));
    }

    private static byte[] bytes(Document d) throws Exception {
        var out = new ByteArrayOutputStream();
        TransformerFactory.newInstance().newTransformer().transform(new DOMSource(d), new StreamResult(out));
        return out.toByteArray();
    }
}
