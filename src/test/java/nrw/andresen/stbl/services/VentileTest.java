package nrw.andresen.stbl.services;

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
        assertTrue(flux.endsWith("|> group(columns: [\"entity_id\"]) |> last()"));
    }

    @Test
    public void testZaehlen() {
        Map<String, Double> letzte = new LinkedHashMap<>();
        letzte.put("bad", 0.0);
        letzte.put("kueche", 12.0);
        // A switch stores 1 for open
        letzte.put("flur", 1.0);
        Instant jetzt = Instant.parse("2026-12-20T10:00:00Z");
        assertEquals(new Ventile.Stand(2, 3, jetzt), Ventile.zaehlen(letzte, jetzt));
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
