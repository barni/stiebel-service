package nrw.andresen.stbl.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SchemaTest {

    @Test
    public void testHeizt() {
        String html = Schema.html(new Schema.Bild("heizt", true, false, true, 9.8, 33.1, 28.6, 28.4, 29.0, 14.2, 42.0,
                620.0, 3.2, 1.74, 5.2, "2:10 h", 9, 13,
                java.util.List.of(new Ventile.Kreis("Bad <1>", 67), new Ventile.Kreis("Büro", 0),
                        new Ventile.Kreis("Flur", 18))));
        // The classes switch the movement on: the fan while heating, the water while the pump runs
        assertTrue(html.contains("<svg class=\"sch heizt pumpe kreis\""));
        assertTrue(html.contains("<text class=\"sch-zahl vl\" x=\"255\" y=\"138\"><tspan class=\"sch-wert\">33,1 °C</tspan>"));
        assertTrue(html.contains("Verdichter <tspan class=\"sch-wert\">42 Hz</tspan>"));
        assertTrue(html.contains("Druck <tspan class=\"sch-wert\">1,74 bar</tspan>"));
        assertTrue(html.contains("aria-label=\"Heizt, außen 9,8 °C, Vorlauf 33,1 °C, Rücklauf 28,6 °C, "
                + "Durchfluss 14,2 l/min, Pumpe der Heizkreise an\""));
        assertTrue(html.contains("Pumpe <tspan class=\"sch-wert\">an</tspan>"));
        // The return runs from the buffer straight to the outdoor unit, the pump sits in the flow
        assertTrue(html.contains("<path class=\"sch-fluss rl\" d=\"M540 252H210\"/>"));
        assertTrue(html.contains("<circle class=\"sch-pumpe\" cx=\"412\" cy=\"150\" r=\"15\"/>"));
        // Four connections at the buffer: the heating circuits leave at the top and come back above the return
        assertTrue(html.contains("d=\"M630 100H740v21h-50v21h50v21h-50v21h50v21H630\""));
        // Buffer value at the bottom where the sensor sits, spread and efficiency from the values, duration in the pill
        assertTrue(html.contains("<text class=\"sch-zahl \" x=\"585\" y=\"256\"><tspan class=\"sch-wert\">28,4 °C</tspan>"));
        assertTrue(html.contains("<tspan class=\"sch-wert\">4,5 K</tspan>"));
        assertTrue(html.contains("Arbeitszahl ≈ <tspan class=\"sch-wert\">5,2</tspan>"));
        assertTrue(html.contains(">Heizt seit 2:10 h</span>"));
        // Open valves only with the setting for them
        assertTrue(html.contains("Offen <tspan class=\"sch-wert\">9 von 13</tspan>"));
        // Picture of the heating circuits: one pipe per room, the name escaped, points by the position
        assertTrue(html.contains("<svg class=\"sch hk kreis\" viewBox=\"0 0 560 158\""));
        assertTrue(html.contains("aria-label=\"Heizkreise: 2 von 3 Ventilen offen\""));
        assertTrue(html.contains("<g class=\"hk-kreis auf\"><text class=\"hk-raum\" x=\"150\" y=\"57\">Bad &lt;1&gt;</text>"));
        assertTrue(html.contains("<path class=\"hk-fluss dicht\" d=\"M176 52H420\"/>"));
        assertTrue(html.contains("<path class=\"hk-fluss weit\" d=\"M176 104H420\"/>"));
        assertTrue(html.contains("<g class=\"hk-kreis\"><text class=\"hk-raum\" x=\"150\" y=\"83\">Büro</text>"));
        assertTrue(html.contains("<tspan class=\"sch-wert\">67 %</tspan>") && html.contains("<tspan class=\"sch-wert\">zu</tspan>"));
        // The count stands once, in the drawing above; no explaining text below the pictures
        assertEquals(1, html.split(">Offen ", -1).length - 1);
        assertFalse(html.contains("class=\"note\""));
        // Heating circuits from warm to cool while their pump runs
        assertTrue(html.contains("<linearGradient id=\"sch-kreis\" gradientUnits=\"userSpaceOnUse\""));
        assertTrue(Schema.CSS.contains(".sch.kreis .sch-fluss.kreis { stroke: url(#sch-kreis); }"));
        // Defrosting swaps the colors of flow and return
        assertTrue(Schema.CSS.contains(".sch.abtauen .sch-fluss.rl { stroke: var(--vorlauf); }"));
    }

    @Test
    public void testAbtauenUndOhneWerte() {
        String abtauen = Schema.html(new Schema.Bild("abtauen", true, true, false, -2.0, 24.0, 27.0, 28.0, 30.0, 20.0, 60.0,
                1500.0, null, 1.7, null, null, null, null, null));
        assertTrue(abtauen.contains("<svg class=\"sch abtauen pumpe heizstab\"") && abtauen.contains(">Taut ab</span>"));
        assertTrue(abtauen.contains("Wärme ≈ <tspan class=\"sch-wert\">–</tspan>") && abtauen.contains("Heizstab an"));
        // Dead CAN bus: no value, no movement
        String ohne = Schema.html(new Schema.Bild("unbekannt", false, false, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, java.util.List.of()));
        assertTrue(ohne.contains("<svg class=\"sch unbekannt\"") && ohne.contains(">Keine Daten</span>"));
        assertFalse(ohne.contains("°C</tspan>"));
        assertTrue(ohne.contains("Pumpe <tspan class=\"sch-wert\">–</tspan>"));
        assertEquals("–", Schema.text(null, 1, "°C"));
        // Summer: the manager has switched the pump of the heating circuits off
        assertTrue(abtauen.contains("Pumpe <tspan class=\"sch-wert\">aus</tspan>"));
        // Standing still in the heating season: the heat pump rests, the circuits keep flowing
        String steht = Schema.html(new Schema.Bild("steht", false, false, true, 9.0, 28.0, 27.0, 27.5, 28.0, 0.0, 0.0,
                0.0, 0.0, 1.7, null, "42 min", 1, 2,
                java.util.List.of(new Ventile.Kreis("Bad", 1), new Ventile.Kreis("Flur", 0))));
        assertTrue(steht.contains("<svg class=\"sch steht kreis\"") && steht.contains(">Stillstand seit 42 min</span>"));
        // Switches with 0 and 1: open or closed without percent and bar
        assertTrue(steht.contains("<tspan class=\"sch-wert\">auf</tspan>") && !steht.contains("hk-spur"));
        // No spread without water flowing through the heat pump
        assertFalse(steht.contains(" K</tspan>"));
    }
}
