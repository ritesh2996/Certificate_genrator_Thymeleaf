package in.ac.project.certify.service;

import in.ac.project.certify.model.CertificateContainer;
import in.ac.project.certify.util.FileValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.AttributedString;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import jakarta.annotation.PostConstruct;

@Service
public class CertificateService {

    private static final Logger logger = LoggerFactory.getLogger(CertificateService.class);

    private static final long MAX_TEMPLATE_IMAGE_SIZE_BYTES = 10L * 1024 * 1024;
    private static final long MAX_CSV_SIZE_BYTES = 5L * 1024 * 1024;
    private static final int MAX_STUDENT_RECORDS = 500;

    private static final Map<String, String> FONT_FILE_MAP = Map.ofEntries(
            Map.entry("Times New Roman", "TimesNewRoman-Regular.ttf"),
            Map.entry("Arial", "Arial-Regular.ttf"),
            Map.entry("Georgia", "Georgia-Regular.ttf"),
            Map.entry("Great Vibes", "GreatVibes-Regular.ttf"),
            Map.entry("Alex Brush", "AlexBrush-Regular.ttf"),
            Map.entry("Allura", "Allura-Regular.ttf"),
            Map.entry("Dancing Script", "DancingScript-Regular.ttf"),
            Map.entry("Playfair Display", "PlayfairDisplay-Regular.ttf"),
            Map.entry("Cinzel", "Cinzel-Regular.ttf"),
            Map.entry("Montserrat", "Montserrat-Regular.ttf"),
            Map.entry("Courier New", "CourierNew-Regular.ttf"),
            Map.entry("Verdana", "Verdana-Regular.ttf"),
            Map.entry("Trebuchet MS", "TrebuchetMS-Regular.ttf"),
            Map.entry("Impact", "Impact-Regular.ttf"),
            Map.entry("Noto Sans Devanagari", "NotoSansDevanagari-Regular.ttf")
    );

    /**
     * Fonts that are not offered in the dropdown but are used to fill gaps in a
     * selected font. Noto Sans Devanagari has no Latin letters, digits or brackets,
     * so the English parts of names ("Ritesh Mete", "Ritesh (Mete)") are drawn
     * with its matching Latin companion, Noto Sans.
     */
    private static final Map<String, String> FALLBACK_FONT_FILE_MAP = Map.of(
            "Noto Sans", "NotoSans-Regular.ttf"
    );

    /** Selected font -> font used for the characters it cannot draw. */
    private static final Map<String, String> FALLBACK_FOR_FONT = Map.of(
            "Noto Sans Devanagari", "Noto Sans"
    );

    private final Map<String, Font> fontCache = new ConcurrentHashMap<>();

    @PostConstruct
    public void initFonts() {
        FONT_FILE_MAP.forEach(this::preloadFont);
        FALLBACK_FONT_FILE_MAP.forEach(this::preloadFont);
    }

    private void preloadFont(String fontName, String fontFile) {
        try {
            getBaseFont(fontName, fontFile);
        } catch (Exception e) {
            logger.error("Failed to load font file /fonts/{} for font '{}'", fontFile, fontName, e);
        }
    }

    private Font loadFont(String fontName, int fontStyle, int fontSize) {
        if (fontName == null || !FONT_FILE_MAP.containsKey(fontName.trim())) {
            throw new IllegalArgumentException("Unsupported font: " + fontName);
        }

        String key = fontName.trim();
        return getBaseFont(key, FONT_FILE_MAP.get(key)).deriveFont(fontStyle, (float) fontSize);
    }

    /**
     * Returns the hidden fallback font for the selected font (same style and size),
     * or null if the selected font has none.
     */
    private Font loadFallbackFont(String fontName, int fontStyle, int fontSize) {
        String fallbackName = fontName == null ? null : FALLBACK_FOR_FONT.get(fontName.trim());
        if (fallbackName == null) {
            return null;
        }
        return getBaseFont(fallbackName, FALLBACK_FONT_FILE_MAP.get(fallbackName))
                .deriveFont(fontStyle, (float) fontSize);
    }

    private Font getBaseFont(String fontName, String fontFile) {
        Font baseFont = fontCache.get(fontName);
        if (baseFont != null) {
            return baseFont;
        }

        try (InputStream is = getClass().getResourceAsStream("/fonts/" + fontFile)) {
            if (is == null) {
                logger.error("Font resource not found: /fonts/{}", fontFile);
                throw new IllegalArgumentException("Unsupported font: " + fontName);
            }
            baseFont = Font.createFont(Font.TRUETYPE_FONT, is);
            fontCache.put(fontName, baseFont);
            logger.info("Loaded font: {}", fontName);
            return baseFont;
        } catch (IOException | FontFormatException e) {
            logger.error("Failed to load font resource /fonts/{} for font '{}'", fontFile, fontName, e);
            throw new IllegalArgumentException("Unsupported font: " + fontName);
        }
    }

    /**
     * Reads recipient names from the first column of the CSV, skipping the header row.
     * Handles quoted fields ("Mete, Ritesh"), escaped quotes ("" inside quotes),
     * line breaks inside quotes, Excel's UTF-8 BOM, and files saved by Excel in
     * Windows-1252 ("CSV" instead of "CSV UTF-8").
     */
    private List<String> readCSVFile(MultipartFile csv) throws IOException {

        String content = decodeCsv(csv.getBytes());

        List<String> students = new ArrayList<>();
        boolean isHeader = true;

        for (List<String> row : parseCsv(content)) {

            if (isHeader) {
                isHeader = false;
                continue;
            }

            if (row.isEmpty()) {
                continue;
            }

            String studentName = row.get(0).trim();

            if (!studentName.isEmpty()) {
                students.add(studentName);
            }
        }

        return students;
    }

    /**
     * Decodes CSV bytes as UTF-8 (removing a BOM if present). If the bytes are not
     * valid UTF-8, falls back to Windows-1252, which Excel uses for plain "CSV".
     */
    private String decodeCsv(byte[] bytes) {
        int offset = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }

        ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, bytes.length - offset);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(buffer)
                    .toString();
        } catch (CharacterCodingException e) {
            logger.info("CSV is not valid UTF-8, reading it as Windows-1252.");
            return new String(bytes, offset, bytes.length - offset, Charset.forName("windows-1252"));
        }
    }

    /**
     * Minimal RFC 4180 CSV parser: splits text into rows of fields.
     */
    private List<List<String>> parseCsv(String content) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean rowHasContent = false;

        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);

            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '"') {
                        field.append('"');   // "" inside quotes is a literal quote
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
                rowHasContent = true;
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
                rowHasContent = true;
            } else if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') {
                    i++;
                }
                if (rowHasContent || field.length() > 0) {
                    row.add(field.toString());
                    rows.add(row);
                }
                row = new ArrayList<>();
                field.setLength(0);
                rowHasContent = false;
            } else {
                field.append(c);
                rowHasContent = true;
            }
        }

        if (rowHasContent || field.length() > 0) {
            row.add(field.toString());
            rows.add(row);
        }

        return rows;
    }

    private void validateInputs(MultipartFile template,
            MultipartFile csv,
            int nameX,
            int nameY,
            String font,
            int fontSize) throws Exception {

        if (template == null || template.isEmpty()) {
            throw new IllegalArgumentException("Template image is required.");
        }

        if (!FileValidator.isValidImageFile(template)) {
            throw new IllegalArgumentException(
                    "Invalid template image. Please upload a JPG, PNG, GIF, BMP, or WEBP image.");
        }

        if (template.getSize() > MAX_TEMPLATE_IMAGE_SIZE_BYTES) {
            throw new IllegalArgumentException("Template image is too large. Maximum size is 10 MB.");
        }

        if (csv == null) {
            throw new IllegalArgumentException("CSV file is required.");
        }

        if (csv.isEmpty()) {
            throw new IllegalArgumentException("CSV file is empty. Please upload a CSV containing student names.");
        }

        if (!FileValidator.isValidCsvFile(csv)) {
            throw new IllegalArgumentException("Invalid CSV file. Please upload a valid .csv file.");
        }

        if (csv.getSize() > MAX_CSV_SIZE_BYTES) {
            throw new IllegalArgumentException("CSV file is too large. Maximum size is 5 MB.");
        }

        if (nameX < 0 || nameY < 0) {
            throw new IllegalArgumentException("Coordinates must be positive.");
        }

        if (font == null || font.trim().isEmpty() || !FONT_FILE_MAP.containsKey(font.trim())) {
            throw new IllegalArgumentException("Unsupported font: " + font);
        }

        if (fontSize <= 0 || fontSize > 200) {
            throw new IllegalArgumentException("Font size must be between 1 and 200.");
        }
    }

    public byte[] generateCertificates(CertificateContainer certificate) throws Exception {

        MultipartFile template = certificate.getTemplate();
        MultipartFile csv = certificate.getCsv();

        int nameX = certificate.getNameX();
        int nameY = certificate.getNameY();
        String font = certificate.getFont();
        int fontSize = certificate.getFontSize();
        boolean isBold = certificate.isBold();
        boolean isItalic = certificate.isItalic();
        String fontColor = certificate.getFontColor();

        validateInputs(template, csv, nameX, nameY, font, fontSize);

        BufferedImage templateImage = ImageIO.read(template.getInputStream());

        if (templateImage == null) {
            throw new IllegalArgumentException("Invalid template image.");
        }

        List<String> students = readCSVFile(csv);

        if (students.isEmpty()) {
            throw new IllegalArgumentException("CSV file is empty or contains no student names.");
        }

        if (students.size() > MAX_STUDENT_RECORDS) {
            throw new IllegalArgumentException(
                    "CSV contains too many records. A maximum of 500 certificates can be generated per request.");
        }

        validateFontSupportsNames(font, students);

        File requestDir = null;

        try {
            requestDir = Files.createTempDirectory("cert_job_").toFile();

            List<File> generatedFiles = new ArrayList<>();
            // File names already used in this batch, so repeated names get _2, _3, ...
            Set<String> usedFileNames = new HashSet<>();

            logger.info("Generating certificates using font: {}", font);

            for (String studentName : students) {

                try {

                    String fileName = buildUniqueFileName(studentName, usedFileNames);

                    File certFile = generateSingleCertificate(
                            templateImage,
                            studentName,
                            nameX,
                            nameY,
                            font,
                            fontSize,
                            isBold,
                            isItalic,
                            fontColor,
                            fileName,
                            requestDir);

                    generatedFiles.add(certFile);

                    logger.info("Generated: {}", studentName);

                } catch (Exception e) {

                    logger.error("Failed to generate certificate for {}: {}", studentName, e.getMessage());
                }
            }

            if (generatedFiles.isEmpty()) {
                throw new Exception("No certificates were generated.");
            }

            logger.info("Successfully generated {} certificates.", generatedFiles.size());

            File zipFile = createZipFile(generatedFiles, requestDir);
            return Files.readAllBytes(zipFile.toPath());

        } finally {
            if (requestDir != null && requestDir.exists()) {
                deleteDirectory(requestDir);
            }
        }
    }

    private File generateSingleCertificate(
            BufferedImage originalTemplate,
            String studentName,
            int nameX,
            int nameY,
            String font,
            int fontSize,
            boolean isBold,
            boolean isItalic,
            String fontColor,
            String fileName,
            File outputDir) throws IOException {

        BufferedImage certificate = new BufferedImage(
                originalTemplate.getWidth(),
                originalTemplate.getHeight(),
                BufferedImage.TYPE_INT_RGB);

        Graphics2D g2d = certificate.createGraphics();

        g2d.setRenderingHint(
                RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);

        g2d.drawImage(originalTemplate, 0, 0, null);

        int fontStyle = Font.PLAIN;
        if (isBold && isItalic) {
            fontStyle = Font.BOLD | Font.ITALIC;
        } else if (isBold) {
            fontStyle = Font.BOLD;
        } else if (isItalic) {
            fontStyle = Font.ITALIC;
        }

        Font selectedFont = loadFont(font, fontStyle, fontSize);
        Font fallbackFont = loadFallbackFont(font, fontStyle, fontSize);
        g2d.setFont(selectedFont);
        g2d.setColor(parseColor(fontColor));

        if (fallbackFont == null || selectedFont.canDisplayUpTo(studentName) == -1) {
            // The selected font can draw the whole name: unchanged original behaviour.
            FontMetrics metrics = g2d.getFontMetrics();

            int textWidth = metrics.stringWidth(studentName);

            int textX = nameX - (textWidth / 2);

            int textY = nameY + (metrics.getAscent() - metrics.getDescent()) / 2;

            g2d.drawString(studentName, textX, textY);
        } else {
            // Mixed name such as "Ritesh (Marathi name)": draw each part with the font that has it.
            TextLayout layout = new TextLayout(
                    buildMixedFontText(studentName, selectedFont, fallbackFont).getIterator(),
                    g2d.getFontRenderContext());

            float textX = nameX - layout.getAdvance() / 2;

            float textY = nameY + (layout.getAscent() - layout.getDescent()) / 2;

            layout.draw(g2d, textX, textY);
        }

        g2d.dispose();

        File certificateFile = new File(outputDir, fileName);

        ImageIO.write(certificate, "png", certificateFile);

        return certificateFile;
    }

    /**
     * Marks each run of characters with the font that can draw it: the selected
     * font where possible, otherwise the fallback font.
     */
    private AttributedString buildMixedFontText(String text, Font primary, Font fallback) {
        AttributedString attributed = new AttributedString(text);

        int runStart = 0;
        Font runFont = null;
        int i = 0;
        while (i < text.length()) {
            int codePoint = text.codePointAt(i);
            Font charFont = primary.canDisplay(codePoint) ? primary : fallback;

            if (runFont != null && charFont != runFont) {
                attributed.addAttribute(TextAttribute.FONT, runFont, runStart, i);
                runStart = i;
            }
            runFont = charFont;
            i += Character.charCount(codePoint);
        }
        if (runFont != null) {
            attributed.addAttribute(TextAttribute.FONT, runFont, runStart, text.length());
        }
        return attributed;
    }

    /**
     * Fails early if the chosen font has no glyphs for some names (for example
     * Marathi/Hindi names with a Latin-only font). Otherwise Java silently draws
     * empty boxes and the user downloads unusable certificates.
     */
    private void validateFontSupportsNames(String fontName, List<String> students) {
        Font font = loadFont(fontName, Font.PLAIN, 12);
        Font fallback = loadFallbackFont(fontName, Font.PLAIN, 12);
        List<String> unsupported = new ArrayList<>();
        boolean hasDevanagari = false;

        for (String name : students) {
            if (!canDisplay(name, font, fallback)) {
                unsupported.add(name);
                hasDevanagari |= name.codePoints()
                        .anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.DEVANAGARI);
            }
        }

        if (!unsupported.isEmpty()) {
            int shown = Math.min(unsupported.size(), 5);
            String examples = String.join(", ", unsupported.subList(0, shown))
                    + (unsupported.size() > shown ? " and " + (unsupported.size() - shown) + " more" : "");
            throw new IllegalArgumentException(
                    "The font '" + fontName.trim() + "' cannot display these names: " + examples
                            + ". Choose a font that supports these characters."
                            + (hasDevanagari ? " For Marathi or Hindi names, choose 'Noto Sans Devanagari'." : ""));
        }
    }

    private boolean canDisplay(String text, Font primary, Font fallback) {
        return text.codePoints().allMatch(cp ->
                primary.canDisplay(cp) || (fallback != null && fallback.canDisplay(cp)));
    }

    /**
     * Builds the PNG file name for one recipient and makes sure it is unique
     * within the batch: "John_Doe_Certificate.png", then "John_Doe_2_Certificate.png", ...
     * Without this, two rows with the same name produce the same ZIP entry and
     * ZipOutputStream fails the whole request with "duplicate entry".
     */
    private String buildUniqueFileName(String studentName, Set<String> usedFileNames) {
        // Keep letters, accents and digits from any language (Marathi, Hindi, accented Latin);
        // drop only characters that are unsafe in file names.
        String baseName = studentName
                .replaceAll("\\s+", "_")
                .replaceAll("[^\\p{L}\\p{M}\\p{N}._-]", "")
                .replaceAll("^[._]+|[._]+$", "");

        if (baseName.isEmpty()) {
            baseName = "Recipient";
        }

        String candidate = baseName;
        int counter = 2;
        // Compare case-insensitively: Windows treats John_Doe and john_doe as the same file.
        while (!usedFileNames.add(candidate.toLowerCase(Locale.ROOT))) {
            candidate = baseName + "_" + counter++;
        }
        return candidate + "_Certificate.png";
    }

    private File createZipFile(List<File> generatedFiles, File outputDir) throws IOException {

        File zipFile = new File(outputDir, "certificates.zip");

        try (FileOutputStream fos = new FileOutputStream(zipFile);
                ZipOutputStream zipOut = new ZipOutputStream(fos)) {

            for (File file : generatedFiles) {

                try (FileInputStream fis = new FileInputStream(file)) {

                    ZipEntry zipEntry = new ZipEntry(file.getName());

                    zipOut.putNextEntry(zipEntry);

                    byte[] buffer = new byte[1024];
                    int length;

                    while ((length = fis.read(buffer)) != -1) {
                        zipOut.write(buffer, 0, length);
                    }

                    zipOut.closeEntry();
                }
            }
        }

        return zipFile;
    }

    private Color parseColor(String colorStr) {
        if (colorStr == null || colorStr.isBlank()) {
            return Color.BLACK;
        }
        try {
            colorStr = colorStr.trim();
            if (!colorStr.startsWith("#") && colorStr.matches("^[0-9a-fA-F]{6}$")) {
                colorStr = "#" + colorStr;
            }
            return Color.decode(colorStr);
        } catch (Exception e) {
            return Color.BLACK;
        }
    }

    private void deleteDirectory(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteDirectory(file);
                } else {
                    file.delete();
                }
            }
        }
        dir.delete();
    }
}