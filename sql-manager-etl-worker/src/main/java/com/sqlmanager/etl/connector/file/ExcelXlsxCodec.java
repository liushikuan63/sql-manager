package com.sqlmanager.etl.connector.file;

import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * P7 lightweight OOXML (.xlsx) reader and writer with zero external dependencies.
 * Supports reading/writing tabular rows with header mapping and inline/shared strings.
 */
public final class ExcelXlsxCodec {

    private ExcelXlsxCodec() {
    }

    public static void writeRows(Path target, List<String> headers, List<List<Object>> rows) throws IOException {
        try (OutputStream os = Files.newOutputStream(target)) {
            writeRows(os, headers, rows);
        }
    }

    public static void writeRows(OutputStream os, List<String> headers, List<List<Object>> rows) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(os, StandardCharsets.UTF_8)) {
            putEntry(zos, "[Content_Types].xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                            + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                            + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
                            + "</Types>");

            putEntry(zos, "_rels/.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                            + "</Relationships>");

            putEntry(zos, "xl/workbook.xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                            + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                            + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                            + "<sheets><sheet name=\"Sheet1\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");

            putEntry(zos, "xl/_rels/workbook.xml.rels",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
                            + "</Relationships>");

            StringBuilder sheet = new StringBuilder();
            sheet.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");

            int rowNum = 1;
            if (headers != null && !headers.isEmpty()) {
                appendRow(sheet, rowNum++, new ArrayList<>(headers));
            }
            if (rows != null) {
                for (List<Object> row : rows) {
                    appendRow(sheet, rowNum++, row);
                }
            }
            sheet.append("</sheetData></worksheet>");
            putEntry(zos, "xl/worksheets/sheet1.xml", sheet.toString());
        }
    }

    public static List<Map<String, String>> readRowsAsMaps(Path source) throws IOException {
        try (InputStream is = Files.newInputStream(source)) {
            return readRowsAsMaps(is);
        }
    }

    public static List<Map<String, String>> readRowsAsMaps(InputStream is) throws IOException {
        byte[] sharedStringsXml = null;
        byte[] sheetXml = null;
        try (ZipInputStream zis = new ZipInputStream(is, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if ("xl/sharedStrings.xml".equals(name)) {
                    sharedStringsXml = readAll(zis);
                } else if ("xl/worksheets/sheet1.xml".equals(name)) {
                    sheetXml = readAll(zis);
                }
            }
        }
        if (sheetXml == null) {
            throw new IOException("Invalid .xlsx file: missing xl/worksheets/sheet1.xml");
        }
        List<String> sharedStrings = sharedStringsXml != null ? parseSharedStrings(sharedStringsXml) : List.of();
        List<List<String>> matrix = parseSheet(sheetXml, sharedStrings);
        if (matrix.isEmpty()) {
            return List.of();
        }
        List<String> headers = matrix.get(0);
        List<Map<String, String>> records = new ArrayList<>();
        for (int i = 1; i < matrix.size(); i++) {
            List<String> row = matrix.get(i);
            Map<String, String> rec = new LinkedHashMap<>();
            for (int c = 0; c < headers.size(); c++) {
                String key = headers.get(c);
                String val = c < row.size() ? row.get(c) : null;
                rec.put(key, val);
            }
            records.add(rec);
        }
        return records;
    }

    private static List<String> parseSharedStrings(byte[] xml) throws IOException {
        try {
            DocumentBuilderFactory f = safeFactory();
            Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
            NodeList sis = doc.getElementsByTagName("si");
            List<String> out = new ArrayList<>(sis.getLength());
            for (int i = 0; i < sis.getLength(); i++) {
                out.add(sis.item(i).getTextContent());
            }
            return out;
        } catch (Exception e) {
            throw new IOException("Failed to parse sharedStrings.xml", e);
        }
    }

    private static List<List<String>> parseSheet(byte[] xml, List<String> sharedStrings) throws IOException {
        try {
            DocumentBuilderFactory f = safeFactory();
            Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
            NodeList rowNodes = doc.getElementsByTagName("row");
            List<List<String>> rows = new ArrayList<>(rowNodes.getLength());
            for (int i = 0; i < rowNodes.getLength(); i++) {
                Element rowEl = (Element) rowNodes.item(i);
                NodeList cells = rowEl.getElementsByTagName("c");
                List<String> rowVals = new ArrayList<>(cells.getLength());
                for (int c = 0; c < cells.getLength(); c++) {
                    Element cell = (Element) cells.item(c);
                    int targetCol = parseColumnIndex(cell.getAttribute("r"), rowVals.size());
                    while (rowVals.size() < targetCol) {
                        rowVals.add(null);
                    }
                    String type = cell.getAttribute("t");
                    String val = null;
                    if ("s".equals(type)) {
                        NodeList vs = cell.getElementsByTagName("v");
                        if (vs.getLength() > 0) {
                            int idx = Integer.parseInt(vs.item(0).getTextContent().trim());
                            val = idx >= 0 && idx < sharedStrings.size() ? sharedStrings.get(idx) : "";
                        }
                    } else if ("inlineStr".equals(type)) {
                        NodeList ts = cell.getElementsByTagName("t");
                        val = ts.getLength() > 0 ? ts.item(0).getTextContent() : "";
                    } else if ("b".equals(type)) {
                        NodeList vs = cell.getElementsByTagName("v");
                        if (vs.getLength() > 0) {
                            String rawBool = vs.item(0).getTextContent().trim();
                            val = ("1".equals(rawBool) || "true".equalsIgnoreCase(rawBool)) ? "true" : "false";
                        }
                    } else if ("e".equals(type)) {
                        val = null;
                    } else {
                        NodeList vs = cell.getElementsByTagName("v");
                        if (vs.getLength() > 0) {
                            val = vs.item(0).getTextContent();
                        }
                    }
                    if (targetCol < rowVals.size()) {
                        rowVals.set(targetCol, val);
                    } else {
                        rowVals.add(val);
                    }
                }
                rows.add(rowVals);
            }
            return rows;
        } catch (Exception e) {
            throw new IOException("Failed to parse worksheet XML", e);
        }
    }

    private static DocumentBuilderFactory safeFactory() throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        return f;
    }

    private static void appendRow(StringBuilder sb, int rowNum, List<Object> values) {
        sb.append("<row r=\"").append(rowNum).append("\">");
        for (int i = 0; i < values.size(); i++) {
            Object v = values.get(i);
            String ref = colRef(i) + rowNum;
            if (v == null) {
                sb.append("<c r=\"").append(ref).append("\"/>");
            } else if (v instanceof Number) {
                sb.append("<c r=\"").append(ref).append("\"><v>").append(v).append("</v></c>");
            } else {
                String s = escapeXml(String.valueOf(v));
                sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t>").append(s).append("</t></is></c>");
            }
        }
        sb.append("</row>");
    }

    private static String colRef(int index) {
        StringBuilder sb = new StringBuilder();
        int n = index;
        while (n >= 0) {
            sb.insert(0, (char) ('A' + (n % 26)));
            n = (n / 26) - 1;
        }
        return sb.toString();
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static final int MAX_XML_ENTRY_BYTES = 32 * 1024 * 1024;
    private static final int MAX_COLUMNS = 16384;

    private static int parseColumnIndex(String ref, int fallbackIndex) throws IOException {
        if (ref == null || ref.isEmpty()) return fallbackIndex;
        int col = 0;
        int letters = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                col = col * 26 + (ch - 'A' + 1);
                letters++;
            } else if (ch >= 'a' && ch <= 'z') {
                col = col * 26 + (ch - 'a' + 1);
                letters++;
            } else {
                break;
            }
            if (col > MAX_COLUMNS) throw new IOException("XLSX column index exceeds safety limit");
        }
        return letters > 0 ? col - 1 : fallbackIndex;
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = is.read(buf)) != -1) {
            total += n;
            if (total > MAX_XML_ENTRY_BYTES) {
                throw new IOException("XLSX XML entry exceeds safety limit");
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}
