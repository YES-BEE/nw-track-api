package com.yesbee.nwtrack.masterdata;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/** SAX worksheet parsing and disk-backed shared strings keep heap independent of file size. */
public class TrolleyImportWorkbook {
    public static final long MAX_BYTES = 500_000_000L;
    private static final int MAX_TEXT = 4096;
    private static final List<String> HEADERS = List.of("Trolley Code", "Tag Name", "Physical Tag UID");
    private static final Set<String> METADATA = Set.of("Original Excel Row", "Status", "Issues");
    public record Issue(String field, String code, String message, String correction) {}
    public record InputRow(int rowNumber, String code, String tagName, String uid, List<Issue> issues) {}

    public static void checkUpload(String name, long bytes) {
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".xlsx"))
            throw new IllegalArgumentException("Only Excel .xlsx files are supported. Download the template.");
        if (bytes <= 0 || bytes > MAX_BYTES)
            throw new IllegalArgumentException("The Excel file must be non-empty and no larger than 500 MB.");
    }

    public void read(Path file, Consumer<InputRow> consumer, Path temporaryDirectory) throws Exception {
        checkArchive(file);
        try (var strings = new DiskStrings(temporaryDirectory);
             var workbook = OPCPackage.open(file.toFile(), PackageAccess.READ)) {
            var reader = new XSSFReader(workbook);
            long[] expanded = {0};
            try (var shared = reader.getSharedStringsData()) {
                if (shared != null) parse(shared, new DefaultHandler() {
                    final StringBuilder value = new StringBuilder();
                    boolean text;
                    @Override public void startElement(String uri, String local, String name, Attributes attributes) {
                        if ("si".equals(local)) value.setLength(0);
                        if ("t".equals(local)) text = true;
                    }
                    @Override public void characters(char[] chars, int start, int length) {
                        if (text) append(value, chars, start, length);
                    }
                    @Override public void endElement(String uri, String local, String name) {
                        if ("t".equals(local)) text = false;
                        if ("si".equals(local)) strings.add(value.toString());
                    }
                }, expanded);
            }
            var sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
            boolean found = false;
            int count = 0;
            while (sheets.hasNext()) {
                try (var input = sheets.next()) {
                    if (++count > 20) throw new IllegalArgumentException("Use the template with at most 20 worksheets.");
                    if ("Data".equals(sheets.getSheetName())) {
                        if (found) throw new IllegalArgumentException("The workbook must have exactly one Data worksheet.");
                        found = true;
                        parse(input, new SheetHandler(strings, consumer), expanded);
                    }
                }
            }
            if (!found) throw new IllegalArgumentException("The Excel file needs a worksheet named Data. Download the template.");
        }
    }

    private static void checkArchive(Path file) throws IOException {
        try (var zip = new ZipFile(file.toFile())) {
            if (zip.size() > 100) throw new IllegalArgumentException("Too many workbook parts. Use the trolley template.");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                boolean metadata = name.endsWith(".rels") || (name.endsWith(".xml")
                        && !name.startsWith("xl/worksheets/") && !name.equals("xl/sharedStrings.xml"));
                if (metadata) {
                    if (entry.getSize() > 1_000_000) throw new IllegalArgumentException("Workbook metadata is too large. Use a clean copy of the trolley template.");
                    try (var input = zip.getInputStream(entry)) {
                        if (input.readNBytes(1_000_001).length > 1_000_000)
                            throw new IllegalArgumentException("Workbook metadata is too large. Use a clean copy of the trolley template.");
                    }
                }
            }
        }
    }

    private static void parse(InputStream input, DefaultHandler handler, long[] expanded) throws Exception {
        var bounded = new FilterInputStream(input) {
            private void count(int n) throws IOException {
                if (n > 0 && (expanded[0] += n) > 2_000_000_000L)
                    throw new IOException("Expanded workbook exceeds the 2 GB processing limit.");
            }
            @Override public int read() throws IOException { int n = in.read(); count(n < 0 ? 0 : 1); return n; }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = in.read(b, off, len); count(n); return n;
            }
        };
        var parser = XMLHelper.newXMLReader();
        parser.setContentHandler(handler);
        parser.parse(new InputSource(bounded));
    }

    private static void append(StringBuilder builder, char[] chars, int start, int length) {
        int remaining = MAX_TEXT - builder.length();
        if (remaining > 0) builder.append(chars, start, Math.min(length, remaining));
    }

    private static final class SheetHandler extends DefaultHandler {
        private final DiskStrings strings;
        private final Consumer<InputRow> consumer;
        private final Map<Integer, String> headers = new HashMap<>();
        private final Map<Integer, String> cells = new HashMap<>();
        private final Map<Integer, String> types = new HashMap<>();
        private final Set<Integer> formulas = new HashSet<>();
        private final StringBuilder value = new StringBuilder();
        private int row, column;
        private boolean capture, headerSeen;
        private String type;
        SheetHandler(DiskStrings strings, Consumer<InputRow> consumer) { this.strings = strings; this.consumer = consumer; }
        @Override public void startElement(String uri, String local, String name, Attributes a) {
            if ("row".equals(local)) {
                row = Integer.parseInt(a.getValue("r"));
                if (row < 1 || row > 1_048_576) throw new IllegalArgumentException("Excel row number is outside the worksheet limit.");
                cells.clear(); types.clear(); formulas.clear();
            } else if ("c".equals(local)) {
                column = 0;
                String reference = a.getValue("r");
                if (reference == null) throw new IllegalArgumentException("A worksheet cell has no Excel reference.");
                for (char c : reference.toCharArray()) { if (c < 'A' || c > 'Z') break; column = column * 26 + c - 'A' + 1; }
                column--;
                type = a.getValue("t"); value.setLength(0);
            } else if ("v".equals(local) || "t".equals(local)) capture = true;
            else if ("f".equals(local)) formulas.add(column);
        }
        @Override public void characters(char[] chars, int start, int length) { if (capture) append(value, chars, start, length); }
        @Override public void endElement(String uri, String local, String name) {
            if ("v".equals(local) || "t".equals(local)) capture = false;
            if ("c".equals(local)) {
                String content = value.toString();
                if ("s".equals(type) && !content.isEmpty()) content = strings.get(Integer.parseInt(content));
                cells.put(column, content); types.put(column, Objects.toString(type, "n"));
                if (cells.size() > 100) throw new IllegalArgumentException("Too many columns. Use the trolley template.");
            } else if ("row".equals(local)) finishRow();
        }
        private void finishRow() {
            if (!headerSeen) {
                if (row != 1) throw new IllegalArgumentException("Place the template headers in Excel row 1.");
                for (var cell : cells.entrySet()) {
                    String h = cell.getValue().trim();
                    if (h.isEmpty()) continue;
                    if (!HEADERS.contains(h) && !METADATA.contains(h))
                        throw new IllegalArgumentException("Unknown column: " + h + ". Use the trolley template.");
                    if (headers.containsValue(h)) throw new IllegalArgumentException("Repeated column: " + h);
                    headers.put(cell.getKey(), h);
                }
                if (!headers.values().containsAll(HEADERS)) throw new IllegalArgumentException("Required columns: " + String.join(", ", HEADERS));
                headerSeen = true;
                return;
            }
            var fields = new HashMap<String, String>();
            var issues = new ArrayList<Issue>();
            for (var header : headers.entrySet()) {
                if (!HEADERS.contains(header.getValue())) continue;
                int col = header.getKey(); String field = header.getValue();
                String content = cells.getOrDefault(col, "");
                fields.put(field, content);
                if (formulas.contains(col)) issues.add(new Issue(field, "FORMULA_NOT_ALLOWED", "Formulas are not accepted.", "Replace the formula with a physical identifier entered as text."));
                else if (!content.isBlank() && !Set.of("s", "inlineStr", "str").contains(types.getOrDefault(col, "n")))
                    issues.add(new Issue(field, "TEXT_REQUIRED", "Identifiers must be text; Excel may have removed leading zeros.", "Format the cell as Text and re-enter the original identifier."));
            }
            if (fields.values().stream().allMatch(String::isBlank) && issues.isEmpty()) return;
            consumer.accept(new InputRow(row, fields.getOrDefault(HEADERS.get(0), ""), fields.getOrDefault(HEADERS.get(1), ""), fields.getOrDefault(HEADERS.get(2), ""), List.copyOf(issues)));
        }
        @Override public void endDocument() {
            if (!headerSeen) throw new IllegalArgumentException("The Data worksheet has no headers.");
        }
    }

    /** Offset index and UTF-8 values live on disk, with a bounded hot-string cache. */
    private static final class DiskStrings implements AutoCloseable {
        final Path indexPath, dataPath;
        final RandomAccessFile index, data;
        final Map<Integer, String> cache = new LinkedHashMap<>(512, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Integer, String> entry) { return size() > 512; }
        };
        DiskStrings(Path dir) throws IOException {
            indexPath = Files.createTempFile(dir, "strings-", ".idx");
            dataPath = Files.createTempFile(dir, "strings-", ".dat");
            index = new RandomAccessFile(indexPath.toFile(), "rw"); data = new RandomAccessFile(dataPath.toFile(), "rw");
        }
        void add(String value) {
            try {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                index.writeLong(data.length()); data.seek(data.length()); data.writeInt(bytes.length); data.write(bytes);
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
        String get(int id) {
            if (id < 0) throw new IllegalArgumentException("Invalid shared string reference.");
            return cache.computeIfAbsent(id, key -> {
                try {
                    index.seek((long) key * 8); data.seek(index.readLong());
                    int length = data.readInt();
                    if (length < 0 || length > MAX_TEXT * 4) throw new IOException("Invalid shared string length.");
                    byte[] bytes = new byte[length]; data.readFully(bytes); return new String(bytes, StandardCharsets.UTF_8);
                } catch (IOException e) { throw new UncheckedIOException(e); }
            });
        }
        @Override public void close() throws IOException {
            try { index.close(); data.close(); } finally { Files.deleteIfExists(indexPath); Files.deleteIfExists(dataPath); }
        }
    }

    public void template(OutputStream output) throws IOException {
        try (var workbook = new SXSSFWorkbook(100)) {
            var data = workbook.createSheet("Data");
            var text = workbook.createCellStyle();
            text.setDataFormat(workbook.createDataFormat().getFormat("@"));
            for (int column = 0; column < HEADERS.size(); column++) {
                data.setDefaultColumnStyle(column, text);
                data.setColumnWidth(column, 6500);
            }
            writeCells(data.createRow(0), HEADERS, text);
            data.createFreezePane(0, 1);
            var instructions = workbook.createSheet("Instructions");
            instructions.setColumnWidth(0, 110 * 256);
            var lines = List.of(
                    "Fill the Data sheet using text values. Keep the three headers in row 1.",
                    "Create new trolleys: enter a unique trolley code. Leave both tag fields blank for an untagged trolley.",
                    "For a tagged trolley, enter its physical UID. A blank tag name defaults to the trolley code.");
            for (int i = 0; i < lines.size(); i++) instructions.createRow(i).createCell(0).setCellValue(lines.get(i));
            workbook.write(output);
        }
    }

    public void write(OutputStream output, Iterable<InputRow> rows) throws IOException {
        try (var workbook = new SXSSFWorkbook(100)) {
            workbook.setCompressTempFiles(true);
            var instructions = workbook.createSheet("Instructions");
            instructions.createRow(0).createCell(0).setCellValue("Enter trolley codes and physical UIDs as Text. Both tag fields may be blank. Only Data is imported. Maximum file size: 500 MB.");
            var data = workbook.createSheet("Data"); var errors = workbook.createSheet("Errors");
            var style = workbook.createCellStyle(); style.setDataFormat(workbook.createDataFormat().getFormat("@"));
            for (int column=0;column<3;column++) data.setDefaultColumnStyle(column,style);
            var errorStyle = workbook.createCellStyle(); errorStyle.cloneStyleFrom(style);
            errorStyle.setFillForegroundColor(IndexedColors.ROSE.getIndex()); errorStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            List<String> headers = new ArrayList<>(HEADERS); headers.addAll(List.of("Original Excel Row", "Status", "Issues"));
            writeCells(data.createRow(0), headers, style);
            writeCells(errors.createRow(0), List.of("Excel Row", "Field", "Entered Value", "Code", "Issue", "How to fix"), style);
            int number = 1, error = 1, errorSheet = 1;
            for (InputRow input : rows) {
                var row = data.createRow(number++);
                writeCells(row, List.of(input.code(), input.tagName(), input.uid(), Integer.toString(input.rowNumber()), input.issues().isEmpty() ? "READY" : "ERROR", input.issues().stream().map(Issue::message).reduce((a,b) -> a + "; " + b).orElse("")), style);
                for (var issue : input.issues()) {
                    if (error >= 1_048_576) {
                        errors=workbook.createSheet("Errors "+(++errorSheet)); error=1;
                        writeCells(errors.createRow(0), List.of("Excel Row", "Field", "Entered Value", "Code", "Issue", "How to fix"), style);
                    }
                    int col = HEADERS.indexOf(issue.field());
                    if (col >= 0) row.getCell(col).setCellStyle(errorStyle);
                    String entered = col == 0 ? input.code() : col == 1 ? input.tagName() : col == 2 ? input.uid() : "";
                    writeCells(errors.createRow(error++), List.of(Integer.toString(input.rowNumber()), issue.field(), entered, issue.code(), issue.message(), issue.correction()), style);
                }
            }
            data.createFreezePane(0, 1); errors.createFreezePane(0, 1);
            for (int c = 0; c < 6; c++) { data.setColumnWidth(c, c == 5 ? 16000 : 6500); errors.setColumnWidth(c, c >= 4 ? 16000 : 6500); }
            workbook.write(output);
        }
    }

    private static void writeCells(Row row, List<String> values, CellStyle style) {
        for (int i = 0; i < values.size(); i++) {
            var cell = row.createCell(i, CellType.STRING); cell.setCellValue(values.get(i)); cell.setCellStyle(style);
        }
    }
}
