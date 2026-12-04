package in.ac.project.certify.service;

import in.ac.project.certify.model.CertificateContainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the bugs fixed in CertificateService:
 * 1. duplicate names crashed ZIP creation
 * 2. non-English names produced empty file names / unreadable boxes
 * 3. CSV parsing broke on quoted commas, escaped quotes and Excel encodings
 * plus the Noto Sans Devanagari font for Marathi / Hindi names.
 */
class CertificateServiceTest {

    private CertificateService service;

    @BeforeEach
    void setUp() {
        service = new CertificateService();
        service.initFonts();
    }

    @Test
    void duplicateNamesGetUniqueFileNames() throws Exception {
        List<String> entries = generate("Name\nJohn Doe\nJane Smith\nJohn Doe\n".getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of(
                "John_Doe_Certificate.png",
                "Jane_Smith_Certificate.png",
                "John_Doe_2_Certificate.png"), entries);
    }

    @Test
    void accentedNamesKeepTheirLettersInFileNames() throws Exception {
        List<String> entries = generate("Name\nJosé Núñez\n!!!\n".getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of("José_Núñez_Certificate.png", "Recipient_Certificate.png"), entries);
    }

    @Test
    void fontThatCannotDrawNamesGivesClearError() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> generate("Name\nरितेश मेटे\n".getBytes(StandardCharsets.UTF_8)));

        assertTrue(ex.getMessage().contains("cannot display these names"));
        assertTrue(ex.getMessage().contains("Noto Sans Devanagari"));
    }

    @Test
    void marathiNamesRenderWithNotoSansDevanagari() throws Exception {
        String csv = "Name\nरितेश मेटे\nप्रथमेश सालोखे\nक्षितिज कुलकर्णी\n";
        List<String> entries = generate(csv.getBytes(StandardCharsets.UTF_8), "Noto Sans Devanagari");

        assertEquals(List.of(
                "रितेश_मेटे_Certificate.png",
                "प्रथमेश_सालोखे_Certificate.png",
                "क्षितिज_कुलकर्णी_Certificate.png"), entries);
    }

    @Test
    void mixedEnglishAndMarathiNamesWorkWithNotoSansDevanagari() throws Exception {
        // Noto Sans Devanagari has no Latin letters; these parts are drawn with Noto Sans.
        String csv = "Name\nRitesh Mete\nRitesh Mete (रितेश मेटे)\nJosé Núñez\n";
        List<String> entries = generate(csv.getBytes(StandardCharsets.UTF_8), "Noto Sans Devanagari");

        assertEquals(List.of(
                "Ritesh_Mete_Certificate.png",
                "Ritesh_Mete_रितेश_मेटे_Certificate.png",
                "José_Núñez_Certificate.png"), entries);
    }

    @Test
    void quotedCommasAndEscapedQuotesAreParsed() throws Exception {
        String csv = "﻿Name,Course\n\"Mete, Ritesh\",AI&DS\n\"Dhere \"\"Swanand\"\"\",AI&DS\n";
        List<String> entries = generate(csv.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of("Mete_Ritesh_Certificate.png", "Dhere_Swanand_Certificate.png"), entries);
    }

    @Test
    void excelWindows1252CsvIsDecoded() throws Exception {
        byte[] csv = "Name\r\nJosé Núñez\r\n".getBytes(Charset.forName("windows-1252"));

        assertEquals(List.of("José_Núñez_Certificate.png"), generate(csv));
    }

    private List<String> generate(byte[] csvBytes) throws Exception {
        return generate(csvBytes, "Arial");
    }

    private List<String> generate(byte[] csvBytes, String font) throws Exception {
        CertificateContainer container = new CertificateContainer(
                new MockMultipartFile("template", "template.png", "image/png", blankPng()),
                new MockMultipartFile("csv", "names.csv", "text/csv", csvBytes),
                400, 200, font, 40, false, false, "#000000");

        byte[] zip = service.generateCertificates(container);

        List<String> names = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    private static byte[] blankPng() throws Exception {
        BufferedImage image = new BufferedImage(800, 400, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
