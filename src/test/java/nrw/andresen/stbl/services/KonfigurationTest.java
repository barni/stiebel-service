package nrw.andresen.stbl.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class KonfigurationTest {

    private static final List<String> DATEI = List.of(
            "## Template",
            "stbl.mail.to=",
            "spring.mail.password=geheim",
            "",
            "## Warnings by mail",
            "#warnung.heizungsdruck.min=1.3",
            "warnung.antwortquote.min=90");

    @Test
    public void testPruefen() {
        Map<String, String> werte = new LinkedHashMap<>();
        Map<String, String> fehler = Konfiguration.pruefen(Map.of(
                "warnung.heizungsdruck.min", " 1,40 ",
                "warnung.starts.proStunde", "8",
                "auswertung.start", "2024-01-01",
                "auswertung.aussentemp.entity", "aussen_temperatur",
                "influx.enabled", "false",
                "stbl.mail.to", "name@example.org"), werte);
        assertTrue(fehler.isEmpty());
        // Decimal comma and trailing zeros are normalised for the file
        assertEquals("1.4", werte.get("warnung.heizungsdruck.min"));
        assertEquals("8", werte.get("warnung.starts.proStunde"));
        assertEquals("false", werte.get("influx.enabled"));
        // Settings that are not in the form are not touched
        assertFalse(werte.containsKey("warnung.hochdruck.max"));
        // The price takes four decimals, other numbers three
        assertTrue(Konfiguration.pruefen(Map.of("auswertung.strompreis", "0,2873"), werte).isEmpty());
        assertEquals("0.2873", werte.get("auswertung.strompreis"));
        assertEquals("höchstens vier Nachkommastellen",
                Konfiguration.pruefen(Map.of("auswertung.strompreis", "0,28731"), werte).get("auswertung.strompreis"));
        assertEquals("höchstens drei Nachkommastellen",
                Konfiguration.pruefen(Map.of("warnung.heizungsdruck.min", "1,4001"), werte)
                        .get("warnung.heizungsdruck.min"));
    }

    @Test
    public void testPruefenUngueltig() {
        Map<String, String> werte = new LinkedHashMap<>();
        Map<String, String> eingabe = new LinkedHashMap<>();
        eingabe.put("warnung.heizungsdruck.min", "abc");
        eingabe.put("warnung.heizungsdruck.max", "9");
        eingabe.put("warnung.starts.proStunde", "2.5");
        eingabe.put("auswertung.start", "2999-01-01");
        // Nothing but a plain name may end up in the file or a Flux query
        eingabe.put("auswertung.aussentemp.entity", "x\") |> drop()");
        eingabe.put("influx.enabled", "vielleicht");
        eingabe.put("stbl.mail.to", "a@b.de\nspring.security.user.password=neu");
        Map<String, String> fehler = Konfiguration.pruefen(eingabe, werte);
        assertEquals(eingabe.keySet(), fehler.keySet());
        assertTrue(werte.isEmpty());
        assertEquals("muss zwischen 1,5 und 3 liegen", fehler.get("warnung.heizungsdruck.max"));
    }

    @Test
    public void testWeitereEinstellungen() {
        Map<String, String> eingabe = new LinkedHashMap<>();
        eingabe.put("influx.enabled", "true");
        eingabe.put("influx.url", "http://10.1.1.123:8086");
        eingabe.put("influx.org", "andresen");
        eingabe.put("influx.bucket", "home");
        eingabe.put("spring.mail.host", "smtp.gmail.com");
        eingabe.put("spring.mail.port", "587");
        eingabe.put("spring.mail.username", "name@example.org");
        eingabe.put("spring.mail.password", "abcd efgh ijkl mnop");
        eingabe.put("spring.mail.properties.mail.smtp.auth", "true");
        eingabe.put("USBtin.port", "/dev/ttyACM0");
        eingabe.put("USBtin.speed", "20000");
        eingabe.put("can.logall", "true");
        Map<String, String> werte = new LinkedHashMap<>();
        assertTrue(Konfiguration.pruefen(eingabe, werte).isEmpty());
        assertEquals("20000", werte.get("USBtin.speed"));
        assertEquals("abcd efgh ijkl mnop", werte.get("spring.mail.password"));

        // An empty password is not changed, an empty optional value is taken as "not set"
        werte.clear();
        assertTrue(Konfiguration.pruefen(Map.of("spring.mail.password", "", "spring.mail.port", ""), werte).isEmpty());
        assertFalse(werte.containsKey("spring.mail.password"));
        assertEquals("", werte.get("spring.mail.port"));
    }

    @Test
    public void testWeitereEinstellungenUngueltig() {
        Map<String, String> eingabe = new LinkedHashMap<>();
        eingabe.put("influx.enabled", "true");
        eingabe.put("influx.url", "");
        eingabe.put("influx.org", "x y");
        eingabe.put("spring.mail.host", "smtp server");
        eingabe.put("spring.mail.port", "70000");
        // Spring would read ${...} as a placeholder, a backslash or line break would change the file
        eingabe.put("spring.mail.password", "x${INFLUX_TOKEN}");
        eingabe.put("USBtin.port", "");
        eingabe.put("USBtin.speed", "");
        Map<String, String> werte = new LinkedHashMap<>();
        Map<String, String> fehler = Konfiguration.pruefen(eingabe, werte);
        assertEquals(Set.of("influx.url", "influx.org", "spring.mail.host", "spring.mail.port",
                "spring.mail.password", "USBtin.port", "USBtin.speed"), fehler.keySet());
        assertEquals("wird gebraucht, solange InfluxDB verwendet wird", fehler.get("influx.url"));
        assertEquals("darf nicht leer sein", fehler.get("USBtin.port"));
        for (String passwort : new String[]{"a\\b", "a\nb=c", " vorn", "hinten ", "ümlaut"}) {
            assertFalse(Konfiguration.pruefen(Map.of("spring.mail.password", passwort), new LinkedHashMap<>())
                    .isEmpty(), passwort);
        }
    }

    @Test
    public void testErsetzenOhneStandard() {
        List<String> datei = List.of("spring.mail.host=smtp.alt.de", "  spring.mail.port=25", "USBtin.speed=20000");
        Map<String, String> werte = new LinkedHashMap<>();
        werte.put("spring.mail.host", "smtp.neu.de");
        // Empty and without a default of the service: the entry is commented out, not written empty
        werte.put("spring.mail.port", "");
        werte.put("spring.mail.username", "");
        werte.put("spring.mail.password", "neu geheim");
        werte.put("USBtin.speed", "20000");
        assertEquals(List.of("spring.mail.host=smtp.neu.de", "#spring.mail.port=25", "USBtin.speed=20000", "",
                Konfiguration.ANGEHAENGT, "spring.mail.password=neu geheim"), Konfiguration.ersetzen(datei, werte));
    }

    @Test
    public void testDruckGrenzenZueinander() {
        Map<String, String> werte = new LinkedHashMap<>();
        Map<String, String> fehler = Konfiguration.pruefen(Map.of("warnung.heizungsdruck.min", "2.5",
                "warnung.heizungsdruck.max", "2"), werte);
        assertEquals("muss unter dem Höchstwert liegen", fehler.get("warnung.heizungsdruck.min"));
    }

    @Test
    public void testErsetzen() {
        Map<String, String> werte = new LinkedHashMap<>();
        werte.put("warnung.heizungsdruck.min", "1.4");
        werte.put("warnung.antwortquote.min", "85");
        werte.put("warnung.spreizung.max", "12");
        // Equal to the default and not in the file: nothing is added
        werte.put("warnung.hochdruck.max", "38.0");
        werte.put("stbl.mail.to", "name@example.org");
        assertEquals(List.of(
                "## Template",
                "stbl.mail.to=name@example.org",
                "spring.mail.password=geheim",
                "",
                "## Warnings by mail",
                "warnung.heizungsdruck.min=1.4",
                "warnung.antwortquote.min=85",
                "",
                Konfiguration.ANGEHAENGT,
                "warnung.spreizung.max=12"), Konfiguration.ersetzen(DATEI, werte));
        // Unchanged values leave the file as it is
        assertEquals(DATEI, Konfiguration.ersetzen(DATEI, Map.of("warnung.antwortquote.min", "90",
                "warnung.heizungsdruck.min", "1.3", "stbl.mail.to", "")));
    }

    @Test
    public void testSpeichernUndStand(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        // The running service was started with the values of the file
        MockEnvironment environment = new MockEnvironment().withProperty("warnung.antwortquote.min", "90")
                .withProperty("spring.mail.password", "geheim");
        Konfiguration konfiguration = new Konfiguration(environment, datei.toString());
        Konfiguration.Stand vorher = konfiguration.stand();
        assertTrue(vorher.schreibbar());
        assertFalse(vorher.neustartNoetig());

        konfiguration.speichern(Map.of("warnung.antwortquote.min", "85"));
        assertEquals(DATEI, Files.readAllLines(ordner.resolve("application.properties.bak")));
        assertTrue(Files.readAllLines(datei).contains("warnung.antwortquote.min=85"));
        // Other entries, also passwords, stay untouched
        assertTrue(Files.readAllLines(datei).contains("spring.mail.password=geheim"));
        Konfiguration.Stand nachher = konfiguration.stand();
        assertTrue(nachher.neustartNoetig());
        Konfiguration.Wert quote = nachher.werte().stream()
                .filter(w -> w.feld().name().equals("warnung.antwortquote.min")).findFirst().orElseThrow();
        assertEquals("85", quote.datei());
        assertEquals("90", quote.laufend());
    }

    @Test
    public void testUebernommen(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        Konfiguration konfiguration = new Konfiguration(new MockEnvironment().withProperty("can.logall", "false"),
                datei.toString());
        java.util.function.Supplier<Konfiguration.Wert> logall = () -> konfiguration.stand().werte().stream()
                .filter(w -> w.feld().name().equals("can.logall")).findFirst().orElseThrow();
        konfiguration.speichern(Map.of("can.logall", "true"));
        assertTrue(logall.get().neustartNoetig());
        // Taken over by the running service: no restart needed any more
        konfiguration.uebernommen("can.logall", "true");
        assertFalse(logall.get().neustartNoetig());
        assertEquals("true", logall.get().laufend());
        // Other settings still need the restart
        assertThrows(IllegalArgumentException.class, () -> konfiguration.uebernommen("USBtin.speed", "50000"));
        assertTrue(KonfigurationSeite.render(konfiguration.stand(), Map.of(), Map.of(), KonfigurationSeite.SOFORT,
                null, null).contains("sofort übernommen, ohne Neustart"));
    }

    @Test
    public void testOhneDatei(@TempDir Path ordner) {
        Konfiguration konfiguration = new Konfiguration(
                new MockEnvironment().withProperty("warnung.hochdruck.max", "40"),
                ordner.resolve("fehlt.properties").toString());
        Konfiguration.Stand stand = konfiguration.stand();
        assertFalse(stand.schreibbar());
        // The running values are shown, so nothing looks like a pending change
        assertFalse(stand.neustartNoetig());
        assertEquals("40", stand.werte().stream().filter(w -> w.feld().name().equals("warnung.hochdruck.max"))
                .findFirst().orElseThrow().datei());
    }

    @Test
    public void testSeite(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        Konfiguration konfiguration = new Konfiguration(new MockEnvironment(), datei.toString());
        String html = KonfigurationSeite.render(konfiguration.stand(), Map.of("stbl.mail.to", "\"><script>"),
                Map.of("stbl.mail.to", "ist keine Mailadresse"), null, "_csrf", "abc");
        assertTrue(html.contains("<a class=\"nav\" href=\"status\">"));
        assertTrue(html.contains("<input type=\"hidden\" name=\"_csrf\" value=\"abc\">"));
        assertTrue(html.contains("name=\"warnung.heizungsdruck.min\" value=\"1,3\""));
        assertTrue(html.contains("Empfänger der Warnmails ist keine Mailadresse."));
        // What was typed is shown again, escaped
        assertTrue(html.contains("value=\"&quot;&gt;&lt;script&gt;\""));
        // The password of the file is never on the page, its field is empty and only says that one is set
        assertFalse(html.contains("geheim"));
        assertTrue(html.contains("<input type=\"password\" autocomplete=\"new-password\" "
                + "id=\"spring-mail-password\" name=\"spring.mail.password\" value=\"\" "
                + "placeholder=\"unverändert\">"));
        assertNull(konfiguration.stand().hinweis());
    }

    @Test
    public void testSeiteNeustart(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        Konfiguration konfiguration = new Konfiguration(new MockEnvironment(), datei.toString());
        String html = KonfigurationSeite.render(konfiguration.stand(), Map.of(), Map.of(),
                KonfigurationSeite.NEUGESTARTET, null, null);
        assertTrue(html.contains("name=\"aktion\" value=\"neustart\">Speichern und neu starten</button>"));
        assertTrue(html.contains("name=\"aktion\" value=\"speichern\">Nur speichern</button>"));
        assertTrue(html.contains("der Dienst läuft mit den neuen Werten"));
        // The waiting page compares with the start time of the service that ends
        String warten = KonfigurationSeite.neustart("2026-10-10T18:13:57Z");
        assertTrue(warten.contains("const alt = \"2026-10-10T18:13:57Z\";"));
        assertTrue(warten.contains("fetch('konfiguration/gestartet'"));
        assertTrue(warten.contains("location.replace('konfiguration?meldung=neugestartet')"));
    }

    @Test
    public void testSeitePushover(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        Konfiguration konfiguration = new Konfiguration(new MockEnvironment(), datei.toString());
        String html = KonfigurationSeite.render(konfiguration.stand(), Map.of(), Map.of(), KonfigurationSeite.TEST,
                "_csrf", "abc", "Testnachricht: Mail gesendet, Pushover fehlgeschlagen: HTTP 400.");
        assertTrue(html.contains("<h3>Pushover</h3>"));
        assertTrue(html.contains("name=\"pushover.token\" value=\"\""));
        // The test button sends the form with its token to the test address, in the section of the notifications
        assertTrue(html.contains("formaction=\"konfiguration/test\" formnovalidate>Testnachricht senden</button>"));
        assertTrue(html.indexOf("Testnachricht senden") > html.indexOf("id=\"benachrichtigungen\"")
                && html.indexOf("Testnachricht senden") < html.indexOf("id=\"warnungen\""));
        assertTrue(html.contains("<p class=\"meldung fehler\">Testnachricht: Mail gesendet, Pushover "
                + "fehlgeschlagen: HTTP 400.</p>"));
        Map<String, String> werte = new LinkedHashMap<>();
        assertEquals(Map.of("pushover.prioritaet", "muss zwischen -2 und 1 liegen"), Konfiguration.pruefen(
                Map.of("pushover.prioritaet", "2", "pushover.user", "uQiRzpo4DXghDmr9QzzfQu27cmVRsG"), werte));
        assertEquals("uQiRzpo4DXghDmr9QzzfQu27cmVRsG", werte.get("pushover.user"));
        // The user key is never shown, like the tokens
        assertEquals(Konfiguration.Typ.GEHEIM, Konfiguration.FELDER.stream()
                .filter(f -> f.name().equals("pushover.user")).findFirst().orElseThrow().typ());
    }

    @Test
    public void testAbschnitte(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        Konfiguration konfiguration = new Konfiguration(new MockEnvironment(), datei.toString());
        String html = KonfigurationSeite.render(konfiguration.stand(), Map.of(), Map.of(), null, null, null);
        // The last value of a source under its field and in the device table
        String mitZuletzt = KonfigurationSeite.render(konfiguration.stand(), Map.of(), Map.of(), null, null, null, null,
                "", Map.of(), Map.of("auswertung.haushalt.zaehler", new Datenquellen.Zuletzt("letzter Wert A", true),
                        "auswertung.geraet.2.zaehler", new Datenquellen.Zuletzt("seit 12 Tagen kein Wert", false),
                        "USBtin.port", new Datenquellen.Zuletzt("Wärmepumpe: letzter Wert B", true)));
        assertTrue(mitZuletzt.contains("<p class=\"hilfe zuletzt\">letzter Wert A</p>"));
        assertTrue(mitZuletzt.contains("<p class=\"hilfe zuletzt fehlertext\">⚠ seit 12 Tagen kein Wert</p>"));
        assertTrue(mitZuletzt.contains("Wärmepumpe: letzter Wert B"));
        // Every setting has its place in a section, nothing lands in "Weitere"
        assertFalse(html.contains("<h2>Weitere</h2>"));
        for (Konfiguration.Feld feld : Konfiguration.FELDER) {
            assertTrue(html.contains("name=\"" + feld.name() + "\""), feld.name());
        }
        // In the order of setting up, with a jump list
        java.util.List<String> ids = java.util.List.of("verbindung", "benachrichtigungen", "warnungen",
                "homeassistant", "auswertung");
        int vorher = -1;
        for (String id : ids) {
            int stelle = html.indexOf("id=\"" + id + "\"");
            assertTrue(stelle > vorher, id);
            vorher = stelle;
            assertTrue(html.contains("<a class=\"nav\" href=\"#" + id + "\">"), id);
        }
        // The devices as table, a device that ran before is preset with "lief schon"
        assertTrue(html.contains("<table class=\"geraete\">"));
        assertTrue(html.contains("name=\"auswertung.geraet.1.vorher\" aria-label=\"Gerät 1: vor dem ersten Wert\">"
                + "<option value=\"true\" selected>lief schon</option>"));
        assertTrue(html.contains("<th>Werte vor Einbau Zähler</th><th>Vor dem ersten Wert</th>"));
        // Settings that apply when saved carry a mark, the others not
        assertTrue(html.contains("<label for=\"warnung-heizungsdruck-min\">Heizungsdruck"), "Label");
        assertTrue(html.matches("(?s).*<label for=\"warnung-heizungsdruck-min\">[^<]*<span class=\"sofort\".*"));
        assertFalse(html.matches("(?s).*<label for=\"mqtt-host\">[^<]*<span class=\"sofort\".*"));
    }

    @Test
    public void testAlarmTage() throws Exception {
        java.nio.file.Path datei = java.nio.file.Files.createTempFile("stbl", ".properties");
        java.nio.file.Files.writeString(datei, "auswertung.geraet.1.zaehler=wallbox_total\nauswertung.geraet.1.alarm=720\n"
                + "auswertung.geraet.2.zaehler=ww_energie\nauswertung.geraet.3.zaehler=klima\nauswertung.geraet.3.alarm=0\n");
        Konfiguration k = new Konfiguration(new MockEnvironment(), datei.toString());
        assertEquals(720, k.alarmStunden("wallbox_total"));
        // without an entry 240 hours, 0 means no warning, an unknown counter has none
        assertEquals(240, k.alarmStunden("ww_energie"));
        assertEquals(0, k.alarmStunden("klima"));
        org.junit.jupiter.api.Assertions.assertNull(k.alarmStunden("anders"));
        assertTrue(Konfiguration.SOFORT.contains("auswertung.geraet.2.alarm"));
        // the sources without a device: the default of the field without an entry
        assertEquals(2, k.stunden("auswertung.haushalt.alarm"));
        assertEquals(24, k.stunden("auswertung.pv.alarm"));
        assertTrue(Konfiguration.SOFORT.contains("auswertung.haushalt.alarm"));
        java.nio.file.Files.delete(datei);
    }

    @Test
    public void testRechteBleibenBeimSpeichern(@TempDir Path ordner) throws Exception {
        Path datei = ordner.resolve("application.properties");
        Files.write(datei, DATEI, StandardCharsets.ISO_8859_1);
        java.util.Set<java.nio.file.attribute.PosixFilePermission> nurBesitzer =
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
        Files.setPosixFilePermissions(datei, nurBesitzer);
        Konfiguration konfiguration = new Konfiguration(new MockEnvironment(), datei.toString());
        konfiguration.speichern(Map.of("warnung.antwortquote.min", "85"));
        // The file holds passwords: it and its copy stay readable for the owner only
        assertEquals(nurBesitzer, Files.getPosixFilePermissions(datei));
        assertEquals(nurBesitzer, Files.getPosixFilePermissions(ordner.resolve("application.properties.bak")));
        konfiguration.speichern(Map.of("warnung.antwortquote.min", "80"));
        assertEquals(nurBesitzer, Files.getPosixFilePermissions(datei));
    }

    @Test
    public void testBucketName() {
        Konfiguration.Feld bucket = Konfiguration.FELDER.stream().filter(f -> f.name().equals("influx.bucket"))
                .findFirst().orElseThrow();
        // What the settings accept, every query accepts too
        for (String name : List.of("home", "home_assistant", "home-assistant", "stbl.data")) {
            assertEquals(name, Konfiguration.normalisieren(bucket, name));
            assertTrue(nrw.andresen.stbl.services.influx.InfluxController.bucketName(name));
        }
        for (String name : List.of("a\"b", "a b", "a%b", "a@b")) {
            assertThrows(IllegalArgumentException.class, () -> Konfiguration.normalisieren(bucket, name));
            assertFalse(nrw.andresen.stbl.services.influx.InfluxController.bucketName(name));
        }
    }
}
