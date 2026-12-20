package nrw.andresen.stbl.services;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Drawing of the plant on the page Anlage: outdoor unit, hydraulic module, buffer and heating circuits with the
 * current values at the pipes. The fan turns and the water moves while the heat pump runs. Pure function from the
 * values to SVG; the animation is CSS only, so the update in place does not restart it.
 */
public final class Schema {

    /**
     * Current values, null if missing or outdated
     *
     * @param art      heizt, abtauen, steht or unbekannt
     * @param pumpe    water flows through the heat pump
     * @param heizstab the electric booster heater is on
     * @param heizkreis the manager has switched on the pump of the heating circuits, null if unknown
     */
    public record Bild(String art, boolean pumpe, boolean heizstab, Boolean heizkreis, Double aussen, Double vorlauf, Double ruecklauf,
                       Double puffer, Double pufferSoll, Double durchfluss, Double hz, Double leistungW,
                       Double waermeKw, Double druck) {
    }

    private Schema() {
    }

    public static String html(Bild b) {
        String zustand = switch (b.art()) {
            case "heizt" -> "Heizt";
            case "abtauen" -> "Taut ab";
            case "steht" -> "Stillstand";
            default -> "Keine Daten";
        };
        StringBuilder s = new StringBuilder("<section class=\"card schema\" aria-label=\"Anlagenschema\">"
                + "<div class=\"sch-kopf\"><h2>Anlagenschema</h2><span class=\"sch-zustand ").append(b.art())
                .append("\">").append(zustand).append("</span></div><div class=\"sch-rahmen\">"
                        + "<svg class=\"sch ").append(b.art()).append(b.pumpe() ? " pumpe" : "")
                .append(b.heizstab() ? " heizstab" : "").append(Boolean.TRUE.equals(b.heizkreis()) ? " kreis" : "").append("\" viewBox=\"0 0 760 310\" role=\"img\" aria-label=\"")
                .append(Rahmen.text(beschreibung(b, zustand))).append("\">");
        // Color of the heating circuits from the flow at the top to the return at the bottom; in user space, as a
        // horizontal pipe has no height to span a gradient
        s.append("<defs><linearGradient id=\"sch-kreis\" gradientUnits=\"userSpaceOnUse\" x1=\"0\" y1=\"130\" "
                + "x2=\"0\" y2=\"200\"><stop class=\"sch-warm\" offset=\"0\"/><stop class=\"sch-kalt\" offset=\"1\"/>"
                + "</linearGradient></defs>");
        // Pipes below the devices: flow at the top from left to right through the hydraulic module, return at the
        // bottom from the buffer straight back to the outdoor unit, past the module
        s.append("<path class=\"sch-rohr vl\" d=\"M210 130H300M450 130H540\"/>"
                + "<path class=\"sch-rohr rl\" d=\"M540 200H210\"/>"
                + "<path class=\"sch-fluss vl\" d=\"M210 130H300M450 130H540\"/>"
                + "<path class=\"sch-fluss rl\" d=\"M540 200H210\"/>"
                // No temperatures from the heating circuits: grey while their pump is off, from warm to cool
                // while it runs, as the water gives its heat to the floor on the way
                + "<path class=\"sch-rohr ohne\" d=\"M630 130H680M680 200H630\"/>"
                + "<path class=\"sch-rohr ohne\" d=\"M680 130h60v14h-50v14h50v14h-50v14h50v14h-60\"/>"
                // From the buffer through the circuits and back, in one piece so the points keep their distance
                + "<path class=\"sch-fluss kreis\" d=\"M630 130H740v14h-50v14h50v14h-50v14h50v14H630\"/>");
        // Outdoor unit with the fan
        s.append("<rect class=\"sch-geraet aussen\" x=\"20\" y=\"80\" width=\"190\" height=\"170\" rx=\"14\"/>"
                + "<circle class=\"sch-ring\" cx=\"115\" cy=\"165\" r=\"60\"/><g class=\"sch-rotor\">"
                + "<path d=\"M115 165c-6-22 2-44 18-52 8 18 2 40-18 52z\"/>"
                + "<path d=\"M115 165c-6-22 2-44 18-52 8 18 2 40-18 52z\" transform=\"rotate(120 115 165)\"/>"
                + "<path d=\"M115 165c-6-22 2-44 18-52 8 18 2 40-18 52z\" transform=\"rotate(240 115 165)\"/></g>"
                + "<circle class=\"sch-nabe\" cx=\"115\" cy=\"165\" r=\"7\"/>");
        // Hydraulic module: only the flow passes through it, with the booster heater and the buffer loading pump;
        // the order of the two inside the module is not known
        s.append("<rect class=\"sch-geraet\" x=\"300\" y=\"80\" width=\"150\" height=\"95\" rx=\"14\"/>"
                + "<path class=\"sch-rohr vl innen\" d=\"M300 130H450\"/>"
                + "<path class=\"sch-fluss vl\" d=\"M300 130H450\"/>"
                + "<rect class=\"sch-stab\" x=\"314\" y=\"119\" width=\"60\" height=\"22\" rx=\"6\"/>"
                + "<path class=\"sch-wendel\" d=\"M321 130l6-6 8 12 8-12 8 12 8-12 6 6\"/>"
                + "<circle class=\"sch-pumpe\" cx=\"412\" cy=\"130\" r=\"15\"/>"
                + "<path class=\"sch-pfeil\" d=\"M405 121v18l15-9z\"/>");
        // Buffer
        s.append("<rect class=\"sch-geraet puffer\" x=\"540\" y=\"70\" width=\"90\" height=\"190\" rx=\"28\"/>");
        titel(s, 115, "Außengerät", "Außen", b.aussen(), 1, "°C");
        titel(s, 375, "Hydraulikmodul", "Durchfluss", b.durchfluss(), 1, "l/min");
        titel(s, 585, "Puffer", "Soll", b.pufferSoll(), 1, "°C");
        // Pump of the heating circuits in the flow behind the buffer
        s.append("<circle class=\"sch-pumpe kreis\" cx=\"657\" cy=\"130\" r=\"13\"/>"
                + "<path class=\"sch-pfeil kreis\" d=\"M651 122v16l13-8z\"/>");
        s.append("<text class=\"sch-name\" x=\"700\" y=\"40\">Heizkreise</text>"
                + "<text class=\"sch-zeile\" x=\"700\" y=\"62\">Pumpe <tspan class=\"sch-wert\">")
                .append(b.heizkreis() == null ? "–" : b.heizkreis() ? "an" : "aus").append("</tspan></text>");
        wert(s, 255, 118, "Vorlauf", b.vorlauf(), 1, "°C", "vl");
        wert(s, 255, 224, "Rücklauf", b.ruecklauf(), 1, "°C", "rl");
        zahl(s, 585, 171, b.puffer(), 1, "°C", "");
        unten(s, 115, 274, "Verdichter", b.hz(), 0, "Hz");
        unten(s, 115, 296, "Leistung ≈", b.leistungW(), 0, "W");
        unten(s, 375, 274, "Druck", b.druck(), 2, "bar");
        unten(s, 375, 296, "Wärme ≈", b.waermeKw(), 1, "kW");
        return s.append("</svg></div><p class=\"note\">Vorlauf und Rücklauf sind an der Wärmepumpe gemessen, also "
                + "zwischen Wärmepumpe und Puffer. Aus den Heizkreisen hinter dem Puffer kommen keine Temperaturen. "
                + "Sie haben eine eigene Pumpe; das Wasser bewegt sich, solange der "
                + "Wärmepumpenmanager sie eingeschaltet meldet (Pumpenstatus 0x01D2). Der Verlauf von Rot nach "
                + "Blau zeigt dann nur, dass das Wasser im Fußboden abkühlt; steht die Pumpe, sind die Heizkreise grau. In der Heizperiode läuft sie "
                + "durchgehend, auch wenn die Wärmepumpe steht. Beim Abtauen fließt das Wasser in dieselbe Richtung, kommt "
                + "aber kälter aus dem Außengerät zurück, als es hineinging; die Farben von Vorlauf und Rücklauf "
                + "tauschen deshalb.</p></section>").toString();
    }

    private static void titel(StringBuilder s, int x, String name, String label, Double wert, int stellen,
                              String einheit) {
        s.append("<text class=\"sch-name\" x=\"").append(x).append("\" y=\"40\">").append(name).append("</text>");
        unten(s, x, 62, label, wert, stellen, einheit);
    }

    private static void unten(StringBuilder s, int x, int y, String label, Double wert, int stellen, String einheit) {
        s.append("<text class=\"sch-zeile\" x=\"").append(x).append("\" y=\"").append(y).append("\">").append(label)
                .append(" <tspan class=\"sch-wert\">").append(text(wert, stellen, einheit)).append("</tspan></text>");
    }

    private static void wert(StringBuilder s, int x, int y, String label, Double wert, int stellen, String einheit,
                             String klasse) {
        s.append("<text class=\"sch-klein\" x=\"").append(x).append("\" y=\"").append(y - (y < 150 ? 18 : -18))
                .append("\">").append(label).append("</text>");
        zahl(s, x, y, wert, stellen, einheit, klasse);
    }

    private static void zahl(StringBuilder s, int x, int y, Double wert, int stellen, String einheit, String klasse) {
        s.append("<text class=\"sch-zahl ").append(klasse).append("\" x=\"").append(x).append("\" y=\"").append(y)
                .append("\"><tspan class=\"sch-wert\">").append(text(wert, stellen, einheit)).append("</tspan></text>");
    }

    static String text(Double wert, int stellen, String einheit) {
        return wert == null ? "–" : String.format(Locale.GERMANY, "%." + stellen + "f", wert) + " " + einheit;
    }

    /**
     * The drawing in words for screen readers
     */
    static String beschreibung(Bild b, String zustand) {
        List<String> teile = new ArrayList<>(List.of(zustand));
        if (b.aussen() != null) {
            teile.add("außen " + text(b.aussen(), 1, "°C"));
        }
        if (b.vorlauf() != null) {
            teile.add("Vorlauf " + text(b.vorlauf(), 1, "°C"));
        }
        if (b.ruecklauf() != null) {
            teile.add("Rücklauf " + text(b.ruecklauf(), 1, "°C"));
        }
        if (b.durchfluss() != null) {
            teile.add("Durchfluss " + text(b.durchfluss(), 1, "l/min"));
        }
        if (b.heizstab()) {
            teile.add("Heizstab an");
        }
        if (b.heizkreis() != null) {
            teile.add("Pumpe der Heizkreise " + (b.heizkreis() ? "an" : "aus"));
        }
        return String.join(", ", teile);
    }

    static final String CSS = """
            .schema { margin-bottom: 16px; padding: 16px 20px 10px; }
            .sch-kopf { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; margin-bottom: 4px; }
            .sch-kopf h2 { margin: 0; }
            .sch-zustand { padding: 2px 10px; border-radius: 999px; font-size: 13px; font-weight: 600;
              background: var(--off-bg); color: var(--muted); }
            .sch-zustand.heizt { background: color-mix(in srgb, var(--accent) 16%, transparent); color: var(--accent); }
            .sch-zustand.abtauen { background: color-mix(in srgb, var(--ruecklauf) 18%, transparent);
              color: var(--ruecklauf); }
            .sch-rahmen { overflow-x: auto; }
            .sch { display: block; width: 100%; min-width: 600px; max-width: 900px; margin: 0 auto; height: auto;
              font-variant-numeric: tabular-nums; }
            .sch text { text-anchor: middle; fill: var(--text); font-size: 14px; }
            .sch .sch-name { font-size: 12px; font-weight: 700; letter-spacing: 0.05em; text-transform: uppercase;
              fill: var(--muted); }
            .sch .sch-zeile { fill: var(--muted); }
            .sch .sch-zeile .sch-wert { fill: var(--text); font-weight: 650; }
            .sch .sch-klein { font-size: 12px; fill: var(--muted); }
            .sch .sch-zahl { font-size: 17px; font-weight: 700; }
            .sch .sch-zahl.vl { fill: var(--vorlauf); }
            .sch .sch-zahl.rl { fill: var(--ruecklauf); }
            .sch-geraet { fill: var(--bg); stroke: var(--line); stroke-width: 2; transition: fill 0.6s, stroke 0.6s; }
            .sch.heizt .sch-geraet.aussen { stroke: var(--accent); }
            .sch.abtauen .sch-geraet.aussen { stroke: var(--ruecklauf);
              fill: color-mix(in srgb, var(--ruecklauf) 20%, var(--bg)); }
            .sch-ring { fill: none; stroke: var(--line); stroke-width: 2; }
            .sch-rotor { fill: var(--muted); transform-origin: 115px 165px; transform-box: view-box;
              transition: fill 0.6s; }
            .sch.heizt .sch-rotor { fill: var(--accent); }
            .sch.abtauen .sch-rotor { fill: var(--ruecklauf); }
            .sch-nabe { fill: var(--card); stroke: var(--muted); stroke-width: 2; }
            .sch-rohr { fill: none; stroke-width: 8; stroke-linecap: round; stroke-linejoin: round; stroke: var(--line); }
            .sch.pumpe .sch-rohr.vl { stroke: color-mix(in srgb, var(--vorlauf) 45%, var(--bg)); }
            .sch.pumpe .sch-rohr.rl { stroke: color-mix(in srgb, var(--ruecklauf) 45%, var(--bg)); }
            .sch-rohr.ohne { stroke-width: 6; }
            .sch-fluss { fill: none; stroke-width: 4; stroke-linecap: round; stroke-dasharray: 2 16; opacity: 0; }
            .sch.pumpe .sch-fluss { opacity: 1; }
            .sch-fluss.vl { stroke: var(--vorlauf); }
            .sch-fluss.rl { stroke: var(--ruecklauf); }
            .sch-fluss.kreis { stroke: var(--muted); stroke-width: 3; }
            .sch.pumpe .sch-fluss.kreis { opacity: 0; }
            .sch.kreis .sch-fluss.kreis { opacity: 1; }
            .sch-stab { fill: var(--card); stroke: var(--line); stroke-width: 2; }
            .sch-wendel { fill: none; stroke: var(--muted); stroke-width: 2; stroke-linejoin: round; }
            .sch.heizstab .sch-stab { stroke: var(--warn); fill: var(--warn-bg); }
            .sch.heizstab .sch-wendel { stroke: var(--warn); }
            .sch-pumpe { fill: var(--card); stroke: var(--muted); stroke-width: 2; }
            .sch-pfeil { fill: var(--muted); }
            .sch.pumpe .sch-pumpe { stroke: var(--vorlauf); }
            .sch.pumpe .sch-pfeil { fill: var(--vorlauf); }
            /* Defrosting: the water keeps its direction but comes back colder from the outdoor unit than it went
               there, so the colors of flow and return change places */
            .sch.abtauen.pumpe .sch-rohr.vl { stroke: color-mix(in srgb, var(--ruecklauf) 45%, var(--bg)); }
            .sch.abtauen.pumpe .sch-rohr.rl { stroke: color-mix(in srgb, var(--vorlauf) 45%, var(--bg)); }
            .sch.abtauen .sch-fluss.vl, .sch.abtauen.pumpe .sch-pumpe:not(.kreis) { stroke: var(--ruecklauf); }
            .sch.abtauen .sch-fluss.rl { stroke: var(--vorlauf); }
            .sch.abtauen .sch-zahl.vl, .sch.abtauen.pumpe .sch-pfeil:not(.kreis) { fill: var(--ruecklauf); }
            .sch.abtauen .sch-zahl.rl { fill: var(--vorlauf); }
            .sch .sch-pumpe.kreis { stroke: var(--muted); }
            .sch .sch-pfeil.kreis { fill: var(--muted); }
            .sch.kreis .sch-pumpe.kreis { stroke: var(--vorlauf); }
            .sch.kreis .sch-pfeil.kreis { fill: var(--vorlauf); }
            .sch-warm { stop-color: var(--vorlauf); }
            .sch-kalt { stop-color: var(--ruecklauf); }
            .sch.kreis .sch-rohr.ohne { stroke: url(#sch-kreis); stroke-opacity: 0.45; }
            .sch.kreis .sch-fluss.kreis { stroke: url(#sch-kreis); }
            @keyframes sch-dreh { to { transform: rotate(360deg); } }
            @keyframes sch-fliess { to { stroke-dashoffset: -18; } }
            @media (prefers-reduced-motion: no-preference) {
              .sch.heizt .sch-rotor { animation: sch-dreh 2.4s linear infinite; }
              .sch.pumpe .sch-fluss { animation: sch-fliess 0.9s linear infinite; }
              .sch.kreis .sch-fluss.kreis { animation: sch-fliess 1.5s linear infinite; }
            }
            """;
}
