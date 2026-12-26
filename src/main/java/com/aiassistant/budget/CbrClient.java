package com.aiassistant.budget;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;

/** Bank of Russia daily rates, https://www.cbr.ru/development/SXML/ */
@Component
class CbrClient {
    private static final Logger LOG = LoggerFactory.getLogger(CbrClient.class);
    private static final DateTimeFormatter QUERY = DateTimeFormatter.ofPattern("dd/MM/uuuu");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private final HttpClient http = createClient();

    private static HttpClient createClient() {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        // The Windows trust store can already contain CBR's CA when this JDK's bundled
        // cacerts does not. Keep certificate and hostname verification scoped to this client.
        if (System.getProperty("os.name", "").startsWith("Windows")
                && System.getProperty("javax.net.ssl.trustStore") == null
                && System.getProperty("javax.net.ssl.trustStoreType") == null) {
            try {
                var roots = KeyStore.getInstance("Windows-ROOT");
                roots.load(null, null);
                var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                managers.init(roots);
                var tls = SSLContext.getInstance("TLS");
                tls.init(null, managers.getTrustManagers(), null);
                builder.sslContext(tls);
            } catch (GeneralSecurityException | IOException error) {
                LOG.warn("Windows trust store unavailable for CBR, using JVM defaults ({})", error.getClass().getSimpleName());
            }
        }
        return builder.build();
    }

    record Quote(LocalDate effectiveDate, BigDecimal rubPerUsd) {}

    Quote fetch(LocalDate day) throws IOException, InterruptedException {
        // Without date_req the feed may return the rate announced for tomorrow.
        var uri = URI.create("https://www.cbr.ru/scripts/XML_daily.asp?date_req=" + QUERY.format(day));
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12)).GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IOException("CBR HTTP " + response.statusCode());
        return parse(day, response.body());
    }

    static Quote parse(LocalDate day, byte[] xml) throws IOException {
        if (xml.length > 256 * 1024) throw new IOException("Oversized CBR response");
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            // XML declares its own encoding (currently windows-1251).
            var root = parser.parse(new ByteArrayInputStream(xml)).getDocumentElement();
            if (!root.getTagName().equals("ValCurs")) throw new IOException("Expected ValCurs");
            LocalDate effective = LocalDate.parse(root.getAttribute("Date"), DATE);
            if (effective.isAfter(day)) throw new IOException("Future CBR quote");
            var entries = root.getElementsByTagName("Valute");
            Quote result = null;
            for (int i = 0; i < entries.getLength(); i++) {
                var entry = (Element) entries.item(i);
                if (!"USD".equals(field(entry, "CharCode"))) continue;
                if (result != null) throw new IOException("Duplicate USD quote");
                int nominal = Integer.parseInt(field(entry, "Nominal"));
                BigDecimal value = new BigDecimal(field(entry, "Value").replace(',', '.'));
                if (nominal <= 0 || value.signum() <= 0) throw new IOException("Invalid USD quote");
                result = new Quote(effective, value.divide(BigDecimal.valueOf(nominal), 8, RoundingMode.UNNECESSARY));
            }
            if (result == null) throw new IOException("No USD quote");
            return result;
        } catch (ParserConfigurationException | SAXException | java.time.DateTimeException |
                 NumberFormatException | ArithmeticException e) {
            throw new IOException("Invalid CBR response", e);
        }
    }

    private static String field(Element entry, String name) throws IOException {
        var elements = entry.getElementsByTagName(name);
        if (elements.getLength() != 1) throw new IOException("Missing or repeated CBR field " + name);
        return elements.item(0).getTextContent().strip();
    }
}
