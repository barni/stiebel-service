package nrw.andresen.stbl.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SchemaTest {

    @Test
    public void testHeizt() {
        String html = Schema.html(new Schema.Bild("heizt", true, false, true, 9.8, 33.1, 28.6, 28.4, 29.0, 14.2, 42.0,
                620.0, 3.2, 1.74));
        // The classes switch the movement on: the fan while heating, the water while the pump runs
        assertTrue(html.contains("<svg class=\"sch heizt pumpe kreis\""));
        assertTrue(html.contains("<text class=\"sch-zahl vl\" x=\"255\" y=\"118\"><tspan class=\"sch-wert\">33,1 °C</tspan>"));
        assertTrue(html.contains("Verdichter <tspan class=\"sch-wert\">42 Hz</tspan>"));
        assertTrue(html.contains("Druck <tspan class=\"sch-wert\">1,74 bar</tspan>"));
        assertTrue(html.contains("aria-label=\"Heizt, außen 9,8 °C, Vorlauf 33,1 °C, Rücklauf 28,6 °C, "
                + "Durchfluss 14,2 l/min, Pumpe der Heizkreise an\""));
        assertTrue(html.contains("Pumpe <tspan class=\"sch-wert\">an</tspan>"));
        // The return runs from the buffer straight to the outdoor unit, the pump sits in the flow
        assertTrue(html.contains("<path class=\"sch-fluss rl\" d=\"M540 200H210\"/>"));
        assertTrue(html.contains("<circle class=\"sch-pumpe\" cx=\"412\" cy=\"130\" r=\"15\"/>"));
        // Heating circuits from warm to cool while their pump runs
        assertTrue(html.contains("<linearGradient id=\"sch-kreis\" gradientUnits=\"userSpaceOnUse\""));
        assertTrue(Schema.CSS.contains(".sch.kreis .sch-fluss.kreis { stroke: url(#sch-kreis); }"));
        // Defrosting swaps the colors of flow and return
        assertTrue(Schema.CSS.contains(".sch.abtauen .sch-fluss.rl { stroke: var(--vorlauf); }"));
    }

    @Test
    public void testAbtauenUndOhneWerte() {
        String abtauen = Schema.html(new Schema.Bild("abtauen", true, true, false, -2.0, 24.0, 27.0, 28.0, 30.0, 20.0, 60.0,
                1500.0, null, 1.7));
        assertTrue(abtauen.contains("<svg class=\"sch abtauen pumpe heizstab\"") && abtauen.contains(">Taut ab</span>"));
        assertTrue(abtauen.contains("Wärme ≈ <tspan class=\"sch-wert\">–</tspan>") && abtauen.contains("Heizstab an"));
        // Dead CAN bus: no value, no movement
        String ohne = Schema.html(new Schema.Bild("unbekannt", false, false, null, null, null, null, null, null, null, null,
                null, null, null));
        assertTrue(ohne.contains("<svg class=\"sch unbekannt\"") && ohne.contains(">Keine Daten</span>"));
        assertFalse(ohne.contains("°C</tspan>"));
        assertTrue(ohne.contains("Pumpe <tspan class=\"sch-wert\">–</tspan>"));
        assertEquals("–", Schema.text(null, 1, "°C"));
        // Summer: the manager has switched the pump of the heating circuits off
        assertTrue(abtauen.contains("Pumpe <tspan class=\"sch-wert\">aus</tspan>"));
        // Standing still in the heating season: the heat pump rests, the circuits keep flowing
        String steht = Schema.html(new Schema.Bild("steht", false, false, true, 9.0, 28.0, 27.0, 27.5, 28.0, 0.0, 0.0,
                0.0, 0.0, 1.7));
        assertTrue(steht.contains("<svg class=\"sch steht kreis\""));
    }
}
