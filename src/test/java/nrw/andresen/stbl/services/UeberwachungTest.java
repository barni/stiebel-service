package nrw.andresen.stbl.services;

import nrw.andresen.stbl.services.can.ValueContainer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class UeberwachungTest {

    private static final Instant START = Instant.parse("2026-10-08T12:00:00Z");

    @Test
    public void testWarnungMitVerzoegerung() {
        Warnung warnung = new Warnung("Antwortquote niedrig", "Regel", Duration.ofMinutes(10));
        assertFalse(warnung.pruefen(true, "80 %", START));
        assertFalse(warnung.pruefen(true, "80 %", START.plusSeconds(540)));
        assertFalse(warnung.isAktiv());
        // Active after 10 minutes, reported only once
        assertTrue(warnung.pruefen(true, "70 %", START.plusSeconds(600)));
        assertFalse(warnung.pruefen(true, "70 %", START.plusSeconds(660)));
        assertTrue(warnung.isAktiv());
        assertEquals("70 %", warnung.getText());
        assertEquals(START.plusSeconds(600), warnung.getAktivSeit());
        // Ends at once, a new problem is reported again
        assertFalse(warnung.pruefen(false, "100 %", START.plusSeconds(720)));
        assertFalse(warnung.isAktiv());
        assertNull(warnung.getText());
        assertFalse(warnung.pruefen(true, "80 %", START.plusSeconds(780)));
    }

    @Test
    public void testWarnungSofort() {
        Warnung warnung = new Warnung("Heizstab läuft", "Regel", Duration.ZERO);
        assertTrue(warnung.pruefen(true, "Heizstab an", START));
        assertFalse(warnung.pruefen(true, "Heizstab an", START.plusSeconds(60)));
    }

    @Test
    public void testMittelBrauchtGenugWerte() {
        Deque<Ueberwachung.Messung> verlauf = new ArrayDeque<>();
        Duration fenster = Duration.ofHours(24);
        // One value a minute for 30 hours: 1,8 bar, then 1,6 bar in the last 24 hours
        for (int minute = 0; minute <= 30 * 60; minute++) {
            Instant zeit = START.plusSeconds(60L * minute);
            Ueberwachung.merken(verlauf, new Ueberwachung.Messung(zeit, minute <= 6 * 60 ? 1.8 : 1.6),
                    fenster.multipliedBy(2));
        }
        Instant jetzt = START.plus(Duration.ofHours(30));
        assertEquals(1.6, Ueberwachung.mittel(verlauf, jetzt.minus(fenster), jetzt), 1e-9);
        // The 24 hours before are covered only for 6 hours, too little for a mean
        assertNull(Ueberwachung.mittel(verlauf, jetzt.minus(fenster.multipliedBy(2)), jetzt.minus(fenster)));
        assertNull(Ueberwachung.mittel(new ArrayDeque<>(), jetzt.minus(fenster), jetzt));
    }

    @Test
    public void testMerkenEntferntAlteWerte() {
        Deque<Ueberwachung.Messung> verlauf = new ArrayDeque<>();
        for (int minute = 0; minute <= 300; minute++) {
            Ueberwachung.merken(verlauf, new Ueberwachung.Messung(START.plusSeconds(60L * minute), 1),
                    Duration.ofHours(4));
        }
        assertEquals(241, verlauf.size());
        assertEquals(START.plusSeconds(60L * 60), verlauf.peekFirst().zeit());
    }

    @Test
    public void testKeinHeizbetrieb() {
        Duration vierStunden = Duration.ofHours(4);
        Instant jetzt = START.plus(vierStunden);
        // 4 hours without a run at 1 °C: warning; at 3 °C or after a run 3 hours ago: none
        assertTrue(Ueberwachung.keinHeizbetrieb(START, 1.0, jetzt, vierStunden, 2));
        assertFalse(Ueberwachung.keinHeizbetrieb(START, 3.0, jetzt, vierStunden, 2));
        assertFalse(Ueberwachung.keinHeizbetrieb(START.plus(Duration.ofHours(1)), -5.0, jetzt, vierStunden, 2));
    }

    @Test
    public void testKurz() {
        assertEquals("4", Ueberwachung.kurz(4));
        assertEquals("2,5", Ueberwachung.kurz(2.5));
        assertEquals("-1,8", Ueberwachung.kurz(-1.83));
    }

    @Test
    public void testStartsInDerLetztenStunde() {
        Deque<ValueContainer<Double>> verlauf = new ArrayDeque<>();
        // Counter every minute, one start every 10 minutes
        Integer starts = null;
        for (int minute = 0; minute <= 70; minute++) {
            Instant zeit = START.plusSeconds(60L * minute);
            starts = Ueberwachung.startsInDerLetztenStunde(verlauf,
                    new ValueContainer<>(17569d + minute / 10, zeit), zeit);
            if (minute < 55) {
                assertNull(starts, "minute " + minute);
            }
        }
        // At 70 min the counter is compared with the value of 15 min: starts at 20, 30 ... 70 min
        assertEquals(6, starts);
        assertTrue(verlauf.size() <= 67);
    }

    @Test
    public void testStartsGleicherZeitstempel() {
        Deque<ValueContainer<Double>> verlauf = new ArrayDeque<>();
        ValueContainer<Double> wert = new ValueContainer<>(100d, START);
        Ueberwachung.startsInDerLetztenStunde(verlauf, wert, START);
        Ueberwachung.startsInDerLetztenStunde(verlauf, wert, START.plusSeconds(60));
        // The same answer is kept only once
        assertEquals(1, verlauf.size());
    }

    @Test
    public void testEinstellungAenderung() {
        Waermepumpe.Einstellung heizkurve = new Waermepumpe.Einstellung("Heizkurve", "Steigung Heizkurve", "", 2,
                null, "");
        Waermepumpe.Einstellung stillstand = new Waermepumpe.Einstellung("Stillstandzeit", "Stillstandzeit", "min", 0,
                null, "");
        assertEquals("Steigung Heizkurve: 0,35 → 0,40", Ueberwachung.aenderung(heizkurve, 0.35, 0.40));
        assertEquals("Stillstandzeit: 20 → 30 min", Ueberwachung.aenderung(stillstand, 20d, 30));
        // Unchanged or nothing known before
        assertNull(Ueberwachung.aenderung(heizkurve, 0.35, 0.35));
        assertNull(Ueberwachung.aenderung(heizkurve, null, 0.35));
        Waermepumpe.Einstellung betriebsart = new Waermepumpe.Einstellung("Betriebsart", "Betriebsart", "", 0, null,
                "", Waermepumpe::betriebsart);
        assertEquals("Betriebsart: Programmbetrieb → Komfortbetrieb", Ueberwachung.aenderung(betriebsart, 2d, 3));
        assertEquals("Betriebsart 11", Waermepumpe.betriebsart(11));
    }

    @Test
    public void testLittleEndian() {
        assertEquals(25, Waermepumpe.littleEndian((short) 0x1900));
        assertEquals(1, Waermepumpe.littleEndian((short) 0x0100));
        assertEquals(0x0201, Waermepumpe.littleEndian((short) 0x0102));
    }

    @Test
    public void testSchwelleOhneNeustart() {
        Ueberwachung u = new Ueberwachung(1.3, 2.5, 90, 3, 38, 10, 2, 4, 0.15, 2.5, 110, 15, 195, 255);
        Warnung druck = u.getWarnungen().get(0);
        assertTrue(druck.getRegel().startsWith("Heizungsdruck unter 1,30 bar"), druck.getRegel());
        assertTrue(u.schwelleSetzen("warnung.heizungsdruck.min", "1.1"));
        assertTrue(druck.getRegel().startsWith("Heizungsdruck unter 1,10 bar"), druck.getRegel());
        // thresholds with decimals are shown with them
        assertTrue(u.schwelleSetzen("warnung.spreizung.max", "7.5"));
        assertTrue(u.getWarnungen().stream().anyMatch(w -> w.getRegel().startsWith("Vorlauf mehr als 7,5 K")));
        assertTrue(u.schwelleSetzen("warnung.abtauung.minuten", "20"));
        assertTrue(u.getWarnungen().stream().anyMatch(w -> w.getRegel().contains("länger als 20 Minuten")));
        // Not a threshold, or an empty value that means the default: only after a restart
        assertFalse(u.schwelleSetzen("can.logall", "true"));
        assertFalse(u.schwelleSetzen("warnung.heizungsdruck.min", ""));
        assertTrue(Konfiguration.SOFORT.contains("warnung.spannung.max"));
        assertFalse(Konfiguration.SOFORT.contains("mqtt.host"));
        assertTrue(Konfiguration.SOFORT.contains("auswertung.strompreis"));
    }

    @Test
    public void testAktuell() {
        Instant jetzt = Instant.parse("2026-11-20T12:00:00Z");
        Ueberwachung.Pruefung frisch = Ueberwachung.aktuellPruefung("Hauszähler aktuell",
                jetzt.minus(Duration.ofMinutes(12)), jetzt, Duration.ofHours(6), "");
        assertTrue(frisch.ok());
        assertEquals("letzter Wert vor 12 min", frisch.text());
        Ueberwachung.Pruefung alt = Ueberwachung.aktuellPruefung("Zähler Wallbox aktuell",
                jetzt.minus(Duration.ofDays(11)), jetzt, Duration.ofDays(10), "");
        assertFalse(alt.ok());
        assertEquals("seit 11 Tagen kein Wert", alt.text());
        assertFalse(Ueberwachung.aktuellPruefung("x", null, jetzt, Duration.ofHours(6), "").ok());
        assertEquals("5 h", Ueberwachung.dauer(Duration.ofHours(5)));
    }

    @org.junit.jupiter.api.Test
    public void testHeissgasText() {
        // 2026-11-23 20:34: full speed in frost, superheat on its setpoint, EXV 37 %
        assertEquals("Heißgas 100,8 °C bei 100 Hz, Überhitzung 6,6 K (Soll 6,4 K), Expansionsventil 37,3 % offen: "
                + "Kältekreis regelt normal, hohe Last.", Ueberwachung.heissgasText(100.8, 100.0, 6.6, 6.4, 37.3));
        assertEquals("Heißgas 104 °C bei 70 Hz, Überhitzung 14 K (Soll 6,4 K), Expansionsventil 100 % offen: "
                + "Verdacht auf zu wenig Kältemittel, Kundendienst prüfen lassen.",
                Ueberwachung.heissgasText(104.0, 70.0, 14.0, 6.4, 100.0));
        // High superheat alone, with the EXV still able to open, is no refrigerant warning
        assertTrue(Ueberwachung.heissgasText(104.0, 70.0, 14.0, 6.4, 50.0).endsWith("hohe Last."));
        assertEquals("Heißgas 101 °C", Ueberwachung.heissgasText(101.0, null, 6.6, null, 37.0));
    }

    @Test
    public void testNurAktuelleWerte() throws Exception {
        Instant jetzt = Instant.parse("2026-12-18T10:00:00Z");
        assertEquals(31.0, Ueberwachung.frisch(new ValueContainer<>(31.0, jetzt.minusSeconds(60)), jetzt), 1e-9);
        // The CAN bus stopped answering 10 minutes ago: the frozen value is not judged
        assertThrows(KeinMesswert.class,
                () -> Ueberwachung.frisch(new ValueContainer<>(31.0, jetzt.minusSeconds(600)), jetzt));
        assertThrows(KeinMesswert.class, () -> Ueberwachung.frisch(null, jetzt));
    }

    @Test
    public void testMeldungMitVorgeschichte() {
        java.util.Map<Instant, Double> punkte = new java.util.LinkedHashMap<>();
        assertEquals("Keine frühere Meldung dieser Art in den gespeicherten Daten der letzten 12 Monate.",
                Ueberwachung.bisher(punkte));
        punkte.put(Instant.parse("2026-11-24T06:10:00Z"), 1.0);
        punkte.put(Instant.parse("2026-11-24T06:30:00Z"), 0.0);
        // A start without an end, e.g. the service was restarted, counts but has no duration
        punkte.put(Instant.parse("2026-12-01T10:00:00Z"), 1.0);
        punkte.put(Instant.parse("2026-12-16T20:08:00Z"), 1.0);
        punkte.put(Instant.parse("2026-12-16T23:08:00Z"), 0.0);
        assertEquals("In den letzten 12 Monaten 3-mal, zuletzt am 16.12.2026 21:08. Sie endete nach 20 min bis 3 h.",
                Ueberwachung.bisher(punkte));

        assertEquals("Gemessen: Heißgas 109 °C\n\nBisher: nie\n\nWas tun: nichts\n\nRegel: über 108 °C",
                Ueberwachung.meldung("Heißgas 109 °C", "nie", "nichts", "über 108 °C"));
        assertEquals("Gemessen: x\n\nRegel: r", Ueberwachung.meldung("x", "", "", "r"));
        Ueberwachung u = new Ueberwachung(1.3, 2.5, 90, 3, 38, 10, 2, 4, 0.15, 2.5, 110, 15, 195, 255);
        assertTrue(u.getWarnungen().stream().noneMatch(w -> w.getHandlung().isEmpty()));
    }
}
