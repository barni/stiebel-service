package nrw.andresen.stbl.services;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class WaermepumpeTest {

    @Test
    public void testWaermeleistung() {
        // 9 l/min and 5,4 K, measured on 21.09.2026
        assertEquals(3.39, Waermepumpe.waermeleistung(9.0, 5.4), 0.01);
        // 12 l/min and 7 K
        assertEquals(5.87, Waermepumpe.waermeleistung(12.0, 7.0), 0.01);
    }

    @Test
    public void testHeizprogramm() {
        // Read on 2026-11-16: Mo-Fr 0x185a, Sa-So 0x1e5c
        assertEquals("06:00–22:30", Waermepumpe.heizprogramm(0x185a));
        assertEquals("07:30–23:00", Waermepumpe.heizprogramm(0x1e5c));
        assertEquals("00:00–24:00", Waermepumpe.heizprogramm(0x0060));
        // 0x8080 as signed raw value means no slot
        assertEquals("kein Zeitraum", Waermepumpe.heizprogramm((short) 0x8080));
    }

    @Test
    public void testAbtauReserve() {
        // Defrost at 2026-11-17 01:22: reference -11.8, compensated -14.9
        assertEquals(0.0, Waermepumpe.abtauReserve(-11.8, -14.9), 0.001);
        // An hour before: compensated -13.8
        assertEquals(1.1, Waermepumpe.abtauReserve(-11.8, -13.8), 0.001);
        // Reference learned again after the defrost
        assertNull(Waermepumpe.abtauReserve(-40, -9.7));
    }

    @Test
    public void testAbtauReserveGueltig() {
        Instant jetzt = Instant.parse("2026-11-17T18:00:00Z");
        // Standstill
        assertFalse(Waermepumpe.abtauReserveGueltig(null, jetzt));
        // Started 10 minutes ago, the reference is learned just now
        assertFalse(Waermepumpe.abtauReserveGueltig(jetzt.minus(Duration.ofMinutes(10)), jetzt));
        assertTrue(Waermepumpe.abtauReserveGueltig(jetzt.minus(Duration.ofMinutes(11)), jetzt));
    }

    @Test
    public void testRohwerte() {
        assertEquals(11, Waermepumpe.ROHWERTE.size());
        // Node and index unique, names as stored in InfluxDB
        assertEquals(Waermepumpe.ROHWERTE.size(), Waermepumpe.ROHWERTE.stream().distinct().count());
        assertTrue(Waermepumpe.ROHWERTE.contains(new Waermepumpe.Rohwert(0x500, (short) 0x0668)));
        assertEquals("Roh_180_06A0", new Waermepumpe.Rohwert(0x180, (short) 0x06a0).name());
        assertEquals("Roh_480_0A37", new Waermepumpe.Rohwert(0x480, (short) 0x0a37).name());
    }

    @Test
    public void testHeizkreispumpe() {
        // PUMPENSTATUS raw: 17 with both pumps, 16 with only the pump of the heating circuits, 1 and 0 in summer
        assertTrue(Waermepumpe.ROHWERTE.contains(Waermepumpe.PUMPENSTATUS));
        assertTrue(Waermepumpe.heizkreispumpe(17));
        assertTrue(Waermepumpe.heizkreispumpe(16));
        assertFalse(Waermepumpe.heizkreispumpe(1));
        assertFalse(Waermepumpe.heizkreispumpe(0));
    }

    @Test
    public void testWaermeleistungOhneDurchfluss() {
        assertEquals(0.0, Waermepumpe.waermeleistung(0.0, 5.4), 0.0001);
    }

    @Test
    public void testWirkleistung() {
        // Fit from the house meter 2024 and 2025: about 0.8 at 600 VA, 0.9 at 800 VA
        assertEquals(474, Waermepumpe.wirkleistung(600), 1);
        assertEquals(722, Waermepumpe.wirkleistung(800), 1);
        // Not more than the apparent power at high load
        assertEquals(2000, Waermepumpe.wirkleistung(2000), 0.001);
        // At least 70 % below the measured range
        assertEquals(210, Waermepumpe.wirkleistung(300), 0.001);
        assertEquals(0, Waermepumpe.wirkleistung(0), 0.001);
    }

    @Test
    public void testNachAnlauf() {
        Instant start = Instant.parse("2026-09-23T04:45:52Z");
        assertFalse(Waermepumpe.nachAnlauf(null, start));
        // 05:01:32 / 06:45:32: pump runs, compressor starting
        assertFalse(Waermepumpe.nachAnlauf(start, start.plusSeconds(40)));
        assertTrue(Waermepumpe.nachAnlauf(start, start.plusSeconds(60)));
        assertTrue(Waermepumpe.nachAnlauf(start, start.plusSeconds(3000)));
    }

    @Test
    public void testAbtauung() {
        Duration lange = Duration.ofMinutes(90);
        // Heating on 2026-09-25 02:40: EXV 20 %, evaporator 9 degC, flow 31.9 degC, 20 Hz
        assertFalse(Waermepumpe.abtauung(20.1, 9.0, 31.9, 20, lange));
        // Defrost 02:43:00: compressor stopped 1.2 min before, EXV 100 %
        assertTrue(Waermepumpe.abtauung(100.0, 19.3, 27.5, 0, Duration.ofSeconds(72)));
        // Defrost 05:11:20 if the EXV value is not yet updated: evaporator 44.1 degC above flow 37.8 degC
        assertTrue(Waermepumpe.abtauung(20.3, 44.1, 37.8, 20, Duration.ofSeconds(120)));
        // Standstill: evaporator warms up above the flow, but the compressor does not run
        assertFalse(Waermepumpe.abtauung(0.0, 24.0, 22.0, 0, lange));
        // Start 2026-09-25 06:41:40 after 1.5 h standstill: the EXV opens to 100 % before the compressor runs
        assertFalse(Waermepumpe.abtauung(100.0, 22.8, 28.5, 0, lange));
        assertFalse(Waermepumpe.abtauung(100.0, 14.4, 31.9, 40, lange));
        // Start 2026-09-26 06:00:40: evaporator 21.9 degC close to the flow 25.2 degC
        assertFalse(Waermepumpe.abtauung(20.8, 21.9, 25.2, 40, lange));
        assertFalse(Waermepumpe.abtauung(20.8, 25.0, 22.0, 40, lange));
        // Service just started, no stop seen yet
        assertFalse(Waermepumpe.abtauung(100.0, 19.3, 27.5, 0, null));
    }

    @Test
    public void testStillstand() {
        Instant stopp = Instant.parse("2026-09-25T02:41:48Z");
        assertNull(Waermepumpe.stillstand(null, null, stopp));
        // Compressor stands still: up to now
        assertEquals(Duration.ofSeconds(72), Waermepumpe.stillstand(null, stopp, stopp.plusSeconds(72)));
        // Compressor runs again: up to the start of the run
        assertEquals(Duration.ofSeconds(132),
                Waermepumpe.stillstand(stopp.plusSeconds(132), stopp, stopp.plusSeconds(160)));
    }

    @Test
    public void testInAbtauung() {
        Instant abtauung = Instant.parse("2026-09-25T05:11:29Z");
        assertFalse(Waermepumpe.inAbtauung(null, abtauung));
        assertTrue(Waermepumpe.inAbtauung(abtauung, abtauung.plusSeconds(40)));
        assertFalse(Waermepumpe.inAbtauung(abtauung, abtauung.plusSeconds(60)));
    }

    @Test
    public void testEnergie() {
        // Heat counters 2026-09-23 22:01 UTC: 111 MWh, 931 kWh, day 7 kWh 458 Wh
        assertEquals(111.938458, Waermepumpe.energie(111, 931, 7, 458), 1e-9);
        // 22:02 UTC after midnight: the day is added to the sum without the 458 Wh
        assertEquals(111.938, Waermepumpe.energie(111, 938, 0, 0), 1e-9);
    }

    @Test
    public void testEnergieFaelltNicht() {
        // Same merge as in getEnergie
        Map<Short, Double> hoechsteEnergie = new HashMap<>();
        short index = 0x0931;
        assertEquals(111.938458, hoechsteEnergie.merge(index, Waermepumpe.energie(111, 931, 7, 458), Math::max), 1e-9);
        assertEquals(111.938458, hoechsteEnergie.merge(index, Waermepumpe.energie(111, 938, 0, 0), Math::max), 1e-9);
        assertEquals(111.938501, hoechsteEnergie.merge(index, Waermepumpe.energie(111, 938, 0, 501), Math::max), 1e-9);
    }

    @Test
    public void testGleichzeitig() {
        Instant summe = Instant.parse("2026-09-23T22:02:09Z");
        // Answers of one request cycle
        assertTrue(Waermepumpe.gleichzeitig(List.of(summe, summe.plusMillis(20), summe.plusMillis(40), summe.plusMillis(60))));
        // New sum with the day value of the previous minute
        assertFalse(Waermepumpe.gleichzeitig(List.of(summe, summe, summe.minusSeconds(60), summe.minusSeconds(60))));
    }

    @Test
    public void testFormeln() {
        assertEquals("0,7", Waermepumpe.zahl(0.7));
        assertEquals("1,24", Waermepumpe.zahl(1.24));
        assertEquals("1,0", Waermepumpe.zahl(1.0));
        assertTrue(Waermepumpe.formelWaermeleistung().startsWith("Volumenstrom [l/min] ÷ 60 × 4,19 kJ/(kg·K)"));
        assertTrue(Waermepumpe.formelWaermeleistung().contains("ersten 60 s"));
        assertTrue(Waermepumpe.formelWaermeleistung().contains("aus dem feinen Vor- und Rücklauf, ohne sie aus den groben"));
        assertTrue(Waermepumpe.formelArbeitszahl().contains("(1,24 − 270 W ÷ Scheinleistung)"));
        assertTrue(Waermepumpe.formelArbeitszahl().contains("0,7 bis 1,0"));
        assertTrue(Waermepumpe.formelAbtauung().contains("innerhalb von 5 min"));
        assertTrue(Waermepumpe.formelAbtauung().contains("mindestens 90 %"));
        assertTrue(Waermepumpe.formelAbtauung().contains("mehr als 5 K"));
    }

    @Test
    public void testMitgelesen() {
        Instant jetzt = Instant.parse("2026-11-15T22:00:00Z");
        // Without can.logall nothing arrives, after switching it off the last value gets old
        assertFalse(Waermepumpe.mitgelesen(null, jetzt));
        assertTrue(Waermepumpe.mitgelesen(jetzt.minusSeconds(10), jetzt));
        assertFalse(Waermepumpe.mitgelesen(jetzt.minusSeconds(61), jetzt));
    }

    @Test
    public void testVorgeschichte() throws Exception {
        Instant jetzt = Instant.parse("2026-11-18T14:00:00Z");
        // Standing still after a restart: the stored stop is taken
        Waermepumpe steht = new Waermepumpe();
        steht.vorgeschichte(null, jetzt.minusSeconds(3600), null);
        assertEquals(jetzt.minusSeconds(3600), steht.getVerdichterGestopptUm());
        assertNull(steht.getVerdichterLaeuftSeit());

        // Running since the restart: the earlier stored start replaces the time seen by the service
        Waermepumpe laeuft = new Waermepumpe();
        java.lang.reflect.Field seit = Waermepumpe.class.getDeclaredField("verdichterLaeuftSeit");
        seit.setAccessible(true);
        seit.set(laeuft, jetzt);
        laeuft.vorgeschichte(jetzt.minusSeconds(42 * 60), jetzt.minusSeconds(90 * 60), jetzt.minusSeconds(80 * 60));
        assertEquals(jetzt.minusSeconds(80 * 60), laeuft.getLaufBeginn());
        assertEquals(jetzt.minusSeconds(42 * 60), laeuft.getVerdichterLaeuftSeit());
        assertEquals(jetzt.minusSeconds(90 * 60), laeuft.getVerdichterGestopptUm());
        // A stored start later than the one seen, or a stop after the start, does not fit and is ignored
        laeuft.vorgeschichte(jetzt, null, null);
        assertEquals(jetzt.minusSeconds(42 * 60), laeuft.getVerdichterLaeuftSeit());
        Waermepumpe falsch = new Waermepumpe();
        seit.set(falsch, jetzt);
        falsch.vorgeschichte(null, jetzt.plusSeconds(60), null);
        assertNull(falsch.getVerdichterGestopptUm());
    }

    @Test
    public void testLaufBeginnUeberAbtauung() {
        Instant t = Instant.parse("2026-11-18T17:00:00Z");
        Instant vorher = t.minusSeconds(40 * 60);
        // Stop 40 s before the start, defrost seen after the stop: the run before continues
        assertEquals(vorher, Waermepumpe.laufBeginn(t, t.minusSeconds(40), t.plusSeconds(20), vorher));
        // No defrost after the stop, or a stop longer than 5 minutes: a new run
        assertEquals(t, Waermepumpe.laufBeginn(t, t.minusSeconds(40), t.minusSeconds(60), vorher));
        assertEquals(t, Waermepumpe.laufBeginn(t, t.minusSeconds(6 * 60), t.plusSeconds(20), vorher));
        assertEquals(t, Waermepumpe.laufBeginn(t, null, null, null));

        // From stored values as on 2026-11-18: run from 16:38, stop 17:28:37, defrost 17:29:17, running again
        java.util.SortedMap<Instant, Double> hz = new java.util.TreeMap<>();
        hz.put(Instant.parse("2026-11-18T16:37:59Z"), 0.0);
        hz.put(Instant.parse("2026-11-18T16:38:19Z"), 28.0);
        hz.put(Instant.parse("2026-11-18T17:26:34Z"), 26.0);
        hz.put(Instant.parse("2026-11-18T17:28:37Z"), 0.0);
        hz.put(Instant.parse("2026-11-18T17:29:17Z"), 48.0);
        hz.put(Instant.parse("2026-11-18T17:38:56Z"), 23.0);
        List<Instant> abtauung = List.of(Instant.parse("2026-11-18T17:29:17Z"), Instant.parse("2026-11-18T17:30:17Z"));
        assertEquals(Instant.parse("2026-11-18T16:38:19Z"), Waermepumpe.laufBeginn(hz, abtauung));
        assertEquals(Instant.parse("2026-11-18T17:29:17Z"), Waermepumpe.laufBeginn(hz, List.of()));
        hz.put(Instant.parse("2026-11-18T17:40:00Z"), 0.0);
        assertNull(Waermepumpe.laufBeginn(hz, abtauung));
    }
}
