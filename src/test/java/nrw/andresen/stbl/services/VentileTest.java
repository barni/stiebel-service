package nrw.andresen.stbl.services;

import nrw.andresen.stbl.services.influx.InfluxController;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class VentileTest {

    @Test
    public void testEintraege() {
        assertEquals(List.of(), Ventile.eintraege(""));
        assertEquals(List.of(), Ventile.eintraege(null));
        // Blanks and empty parts do not count, an entry given twice counts once
        assertEquals(List.of("bad_ventil", "*_stellgroesse", "kueche_*"),
                Ventile.eintraege(" bad_ventil , *_stellgroesse,,kueche_*,bad_ventil"));
        // Nothing that could leave the pattern of the query
        for (String falsch : List.of("a/b", "a|b", "a.b", "a*b", "**", "*", "a\"b", "a b", "ä")) {
            assertThrows(IllegalArgumentException.class, () -> Ventile.eintraege(falsch), falsch);
        }
        assertThrows(IllegalArgumentException.class, () -> Ventile.eintraege("a".repeat(65)));
        StringBuilder viele = new StringBuilder();
        for (int n = 0; n <= Ventile.HOECHSTENS; n++) {
            viele.append("v").append(n).append(",");
        }
        assertThrows(IllegalArgumentException.class, () -> Ventile.eintraege(viele.toString()));
    }

    @Test
    public void testFlux() {
        String flux = Ventile.flux("home_assistant", List.of("bad_ventil", "*_stellgroesse", "kueche_*"),
                Ventile.KURZ);
        assertTrue(flux.startsWith("from(bucket: \"home_assistant\") |> range(start: -10m)"));
        assertTrue(Ventile.flux("b", List.of("a"), Ventile.SUCHEN).contains("range(start: -129600m)"));
        assertTrue(flux.contains("r.entity_id =~ /^(bad_ventil|.*_stellgroesse|kueche_.*)$/"));
        assertTrue(flux.endsWith("|> group(columns: [\"entity_id\"]) |> sort(columns: [\"_time\"]) |> last()"));
    }

    @Test
    public void testZaehlen() {
        Map<String, InfluxController.Letzter> letzte = new LinkedHashMap<>();
        letzte.put("kueche_stell", new InfluxController.Letzter(12.0, "Küche Stellgröße Heizung"));
        letzte.put("bad_stell", new InfluxController.Letzter(0.0, "Bad Stellgröße Heizung"));
        // Without a display name the entity stands in
        letzte.put("flur_kg_stellgroesse_heizung", new InfluxController.Letzter(1.0, null));
        Instant jetzt = Instant.parse("2026-12-20T10:00:00Z");
        assertEquals(new Ventile.Stand(2, 3, jetzt, List.of(new Ventile.Kreis("Bad Stellgröße", 0.0),
                new Ventile.Kreis("flur kg stellgroesse", 1.0), new Ventile.Kreis("Küche Stellgröße", 12.0))),
                Ventile.zaehlen(letzte, jetzt));
    }

    @Test
    public void testNamen() {
        assertEquals(List.of("Bad", "Flur KG"), Ventile.namen(List.of("Bad Stellgröße Heizung", "Flur KG Stellgröße Heizung")));
        assertEquals(List.of("Bad", "Küche"), Ventile.namen(List.of("Ventil Bad", "ventil Küche")));
        // At least one word stays, a single name stays as it is
        assertEquals(List.of("Ventil", "Ventil"), Ventile.namen(List.of("Ventil", "Ventil")));
        assertEquals(List.of("Heizung Bad", "Heizung"), Ventile.namen(List.of("Heizung Bad", "Heizung")));
        assertEquals(List.of("Bad Stellgröße"), Ventile.namen(List.of("Bad Stellgröße")));
    }

    @Test
    public void testEinstellung() {
        Map<String, String> werte = new LinkedHashMap<>();
        assertTrue(Konfiguration.pruefen(Map.of(Ventile.ENTITIES, " a , *_b ", Ventile.BUCKET, "home_assistant"),
                werte).isEmpty());
        assertEquals("a,*_b", werte.get(Ventile.ENTITIES));
        assertEquals("home_assistant", werte.get(Ventile.BUCKET));
        assertTrue(Konfiguration.pruefen(Map.of(Ventile.ENTITIES, "a/b"), new LinkedHashMap<>())
                .containsKey(Ventile.ENTITIES));
        assertTrue(Konfiguration.SOFORT.contains(Ventile.ENTITIES) && Konfiguration.SOFORT.contains(Ventile.BUCKET));
    }
}
