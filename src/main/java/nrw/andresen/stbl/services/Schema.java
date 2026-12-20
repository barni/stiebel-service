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
     * @param offen    open valves of the heating circuits and
     * @param ventile  their number, both null without the setting for them
     * @param kreise   the valves one by one for the picture of the heating circuits, empty without them
     * @param seit     how long the heat pump has been running or standing still, e.g. "2:10 h", null if unknown
     */
    public record Bild(String art, boolean pumpe, boolean heizstab, Boolean heizkreis, Double aussen, Double vorlauf, Double ruecklauf,
                       Double puffer, Double pufferSoll, Double durchfluss, Double hz, Double leistungW,
                       Double waermeKw, Double druck, Double arbeitszahl, String seit,
                       Integer offen, Integer ventile, java.util.List<Ventile.Kreis> kreise) {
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
                .append("\">").append(zustand).append(b.seit() == null ? "" : " seit " + Rahmen.text(b.seit()))
                .append("</span></div><div class=\"sch-rahmen\">"
                        + "<svg class=\"sch ").append(b.art()).append(b.pumpe() ? " pumpe" : "")
                .append(b.heizstab() ? " heizstab" : "").append(Boolean.TRUE.equals(b.heizkreis()) ? " kreis" : "").append("\" viewBox=\"0 0 760 357\" role=\"img\" aria-label=\"")
                .append(Rahmen.text(beschreibung(b, zustand))).append("\">");
        // Color of the heating circuits from the flow at the top to the return at the bottom; in user space, as a
        // horizontal pipe has no height to span a gradient
        s.append("<defs><linearGradient id=\"sch-kreis\" gradientUnits=\"userSpaceOnUse\" x1=\"0\" y1=\"100\" "
                + "x2=\"0\" y2=\"205\"><stop class=\"sch-warm\" offset=\"0\"/><stop class=\"sch-kalt\" offset=\"1\"/>"
                + "</linearGradient></defs>");
        // Pipes below the devices. The buffer has four connections at different heights: in the middle the flow
        // from the hydraulic module, at the top the flow to the heating circuits, below it their return and at the
        // bottom the return straight back to the outdoor unit, past the module.
        s.append("<path class=\"sch-rohr vl\" d=\"M210 150H300M450 150H540\"/>"
                + "<path class=\"sch-rohr rl\" d=\"M540 252H210\"/>"
                + "<path class=\"sch-fluss vl\" d=\"M210 150H300M450 150H540\"/>"
                + "<path class=\"sch-fluss rl\" d=\"M540 252H210\"/>"
                // No temperatures from the heating circuits: grey while their pump is off, from warm to cool
                // while it runs, as the water gives its heat to the floor on the way
                + "<path class=\"sch-rohr ohne\" d=\"M630 100H680M680 205H630\"/>"
                + "<path class=\"sch-rohr ohne\" d=\"M680 100h60v21h-50v21h50v21h-50v21h50v21h-60\"/>"
                // From the buffer through the circuits and back, in one piece so the points keep their distance
                + "<path class=\"sch-fluss kreis\" d=\"M630 100H740v21h-50v21h50v21h-50v21h50v21H630\"/>");
        // Outdoor unit with the fan
        s.append("<rect class=\"sch-geraet aussen\" x=\"20\" y=\"85\" width=\"190\" height=\"190\" rx=\"14\"/>"
                + "<circle class=\"sch-ring\" cx=\"115\" cy=\"180\" r=\"60\"/><g class=\"sch-rotor\">"
                + "<path d=\"M115 180c-6-22 2-44 18-52 8 18 2 40-18 52z\"/>"
                + "<path d=\"M115 180c-6-22 2-44 18-52 8 18 2 40-18 52z\" transform=\"rotate(120 115 180)\"/>"
                + "<path d=\"M115 180c-6-22 2-44 18-52 8 18 2 40-18 52z\" transform=\"rotate(240 115 180)\"/></g>"
                + "<circle class=\"sch-nabe\" cx=\"115\" cy=\"180\" r=\"7\"/>");
        // Hydraulic module: only the flow passes through it, with the booster heater and the buffer loading pump;
        // the order of the two inside the module is not known
        s.append("<rect class=\"sch-geraet\" x=\"300\" y=\"100\" width=\"150\" height=\"95\" rx=\"14\"/>"
                + "<path class=\"sch-rohr vl innen\" d=\"M300 150H450\"/>"
                + "<path class=\"sch-fluss vl\" d=\"M300 150H450\"/>"
                + "<rect class=\"sch-stab\" x=\"314\" y=\"139\" width=\"60\" height=\"22\" rx=\"6\"/>"
                + "<path class=\"sch-wendel\" d=\"M321 150l6-6 8 12 8-12 8 12 8-12 6 6\"/>"
                + "<circle class=\"sch-pumpe\" cx=\"412\" cy=\"150\" r=\"15\"/>"
                + "<path class=\"sch-pfeil\" d=\"M405 141v18l15-9z\"/>");
        // Buffer
        s.append("<rect class=\"sch-geraet puffer\" x=\"540\" y=\"78\" width=\"90\" height=\"200\" rx=\"28\"/>");
        titel(s, 115, "Außengerät", "Außen", b.aussen(), 1, "°C");
        titel(s, 375, "Hydraulikmodul", "Durchfluss", b.durchfluss(), 1, "l/min");
        titel(s, 585, "Puffer", "Soll", b.pufferSoll(), 1, "°C");
        // Pump of the heating circuits in the flow behind the buffer
        s.append("<circle class=\"sch-pumpe kreis\" cx=\"657\" cy=\"100\" r=\"13\"/>"
                + "<path class=\"sch-pfeil kreis\" d=\"M651 92v16l13-8z\"/>");
        s.append("<text class=\"sch-name\" x=\"700\" y=\"40\">Heizkreise</text>"
                + "<text class=\"sch-zeile\" x=\"700\" y=\"62\">Pumpe <tspan class=\"sch-wert\">")
                .append(b.heizkreis() == null ? "–" : b.heizkreis() ? "an" : "aus").append("</tspan></text>");
        klein(s, 255, 120, "Vorlauf");
        zahl(s, 255, 138, b.vorlauf(), 1, "°C", "vl");
        // The spread only says something while the water flows
        Double spreizung = b.pumpe() && b.vorlauf() != null && b.ruecklauf() != null
                ? b.vorlauf() - b.ruecklauf() : null;
        klein(s, 255, 180, "Spreizung");
        unten(s, 255, 198, "", spreizung, 1, "K");
        klein(s, 255, 222, "Rücklauf");
        zahl(s, 255, 240, b.ruecklauf(), 1, "°C", "rl");
        // The sensor of the buffer sits at its bottom
        zahl(s, 585, 256, b.puffer(), 1, "°C", "");
        klein(s, 375, 226, "Ladekreis");
        klein(s, 712, 232, "Heizkreis");
        // Valves of the rooms, only with the setting for them
        if (b.offen() != null && b.ventile() != null) {
            s.append("<text class=\"sch-zeile\" x=\"700\" y=\"254\">Offen <tspan class=\"sch-wert\">").append(b.offen())
                    .append(" von ").append(b.ventile()).append("</tspan></text>");
        }
        unten(s, 115, 298, "Verdichter", b.hz(), 0, "Hz");
        unten(s, 115, 320, "Leistung ≈", b.leistungW(), 0, "W");
        unten(s, 375, 298, "Druck", b.druck(), 2, "bar");
        unten(s, 375, 320, "Wärme ≈", b.waermeKw(), 1, "kW");
        unten(s, 375, 342, "Arbeitszahl ≈", b.arbeitszahl(), 1, "");
        s.append("</svg></div>");
        kreise(s, b);
        return s.append("<p class=\"note\">Vorlauf und Rücklauf sind an der Wärmepumpe gemessen, also "
                + "zwischen Wärmepumpe und Puffer. Aus den Heizkreisen hinter dem Puffer kommen keine Temperaturen. "
                + "Sie haben eine eigene Pumpe; das Wasser bewegt sich, solange der "
                + "Wärmepumpenmanager sie eingeschaltet meldet (Pumpenstatus 0x01D2). Der Verlauf von Rot nach "
                + "Blau zeigt dann nur, dass das Wasser im Fußboden abkühlt; steht die Pumpe, sind die Heizkreise grau. In der Heizperiode läuft sie "
                + "durchgehend, auch wenn die Wärmepumpe steht. Die Temperatur im Puffer misst der Fühler unten im Speicher, dort kommt der "
                + "Rücklauf der Heizkreise an. Die Spreizung ist Vorlauf minus Rücklauf und steht nur da, solange Wasser "
                + "durch die Wärmepumpe fließt. Beim Abtauen fließt das Wasser in dieselbe Richtung, kommt "
                + "aber kälter aus dem Außengerät zurück, als es hineinging; die Farben von Vorlauf und Rücklauf "
                + "tauschen deshalb.").append(b.kreise() == null || b.kreise().isEmpty() ? ""
                : " Das Bild der Heizkreise zeigt je Raum, wie weit der Raumregler das Ventil öffnet; den Durchfluss "
                + "der einzelnen Kreise misst niemand.").append("</p></section>").toString();
    }

    /**
     * The heating circuits between the two manifolds, one pipe per room with its valve: colored from warm to cool
     * for an open valve, with points the closer the further it is open, moving while the pump runs
     */
    private static void kreise(StringBuilder s, Bild b) {
        java.util.List<Ventile.Kreis> kreise = b.kreise();
        if (kreise == null || kreise.isEmpty()) {
            return;
        }
        // Switches store 0 and 1: no percent and no bar then
        boolean schalter = kreise.stream().allMatch(k -> k.wert() <= 1);
        int oben = 70, abstand = 26, unten = oben + (kreise.size() - 1) * abstand;
        long offen = kreise.stream().filter(k -> k.wert() > 0).count();
        s.append("<div class=\"sch-rahmen\"><svg class=\"sch hk").append(Boolean.TRUE.equals(b.heizkreis()) ? " kreis" : "")
                .append("\" viewBox=\"0 0 760 ").append(unten + 54).append("\" role=\"img\" aria-label=\"Heizkreise: ")
                .append(offen).append(" von ").append(kreise.size()).append(" Ventilen offen\">"
                        + "<defs><linearGradient id=\"hk-verlauf\" gradientUnits=\"userSpaceOnUse\" x1=\"250\" y1=\"0\" "
                        + "x2=\"600\" y2=\"0\"><stop class=\"sch-warm\" offset=\"0\"/><stop class=\"sch-kalt\" offset=\"1\"/>"
                        + "</linearGradient></defs>"
                        + "<text class=\"sch-name\" x=\"232\" y=\"34\">Vorlauf</text>"
                        + "<text class=\"sch-name\" x=\"618\" y=\"34\">Rücklauf</text>"
                        + "<text class=\"sch-zeile\" x=\"425\" y=\"34\">Offen <tspan class=\"sch-wert\">").append(offen)
                .append(" von ").append(kreise.size()).append("</tspan></text>")
                .append("<rect class=\"hk-balken vl\" x=\"224\" y=\"").append(oben - 18).append("\" width=\"16\" height=\"")
                .append(unten - oben + 36).append("\" rx=\"8\"/><rect class=\"hk-balken rl\" x=\"610\" y=\"")
                .append(oben - 18).append("\" width=\"16\" height=\"").append(unten - oben + 36).append("\" rx=\"8\"/>")
                .append("<path class=\"hk-zu vl\" d=\"M232 ").append(unten + 18).append("v22H160\"/>"
                        + "<path class=\"hk-zu rl\" d=\"M618 ").append(unten + 18).append("v22H680\"/>"
                        + "<text class=\"sch-klein hk-links\" x=\"152\" y=\"").append(unten + 44).append("\">vom Puffer</text>"
                        + "<text class=\"sch-klein hk-rechts\" x=\"688\" y=\"").append(unten + 44).append("\">zum Puffer</text>");
        int y = oben;
        for (Ventile.Kreis k : kreise) {
            boolean auf = k.wert() > 0;
            double anteil = schalter ? 0.5 : Math.min(1, k.wert() / 100);
            String rohr = "M240 " + y + "H610";
            s.append("<g class=\"hk-kreis").append(auf ? " auf" : "").append("\"><text class=\"hk-raum\" x=\"206\" y=\"")
                    .append(y + 5).append("\">").append(Rahmen.text(k.name())).append("</text><path class=\"hk-rohr\" d=\"")
                    .append(rohr).append("\"/>");
            if (auf) {
                s.append("<path class=\"hk-fluss ").append(anteil > 0.6 ? "dicht" : anteil > 0.25 ? "mittel" : "weit")
                        .append("\" d=\"").append(rohr).append("\"/>");
            }
            s.append("<path class=\"hk-ventil\" d=\"M262 ").append(y - 7).append("v14l12-7zM286 ").append(y - 7)
                    .append("v14l-12-7z\"/>");
            if (!schalter) {
                s.append("<rect class=\"hk-spur\" x=\"644\" y=\"").append(y - 4).append("\" width=\"60\" height=\"8\" rx=\"4\"/>");
                if (auf) {
                    s.append("<rect class=\"hk-stand\" x=\"644\" y=\"").append(y - 4).append("\" width=\"")
                            .append(String.format(Locale.ROOT, "%.1f", Math.max(8, 60 * anteil)))
                            .append("\" height=\"8\" rx=\"4\"/>");
                }
            }
            s.append("<text class=\"hk-wert\" x=\"752\" y=\"").append(y + 5).append("\"><tspan class=\"sch-wert\">")
                    .append(!auf ? "zu" : schalter ? "auf" : String.format(Locale.GERMANY, "%.0f %%", k.wert()))
                    .append("</tspan></text></g>");
            y += abstand;
        }
        s.append("</svg></div>");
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

    private static void klein(StringBuilder s, int x, int y, String label) {
        s.append("<text class=\"sch-klein\" x=\"").append(x).append("\" y=\"").append(y).append("\">").append(label)
                .append("</text>");
    }

    private static void zahl(StringBuilder s, int x, int y, Double wert, int stellen, String einheit, String klasse) {
        s.append("<text class=\"sch-zahl ").append(klasse).append("\" x=\"").append(x).append("\" y=\"").append(y)
                .append("\"><tspan class=\"sch-wert\">").append(text(wert, stellen, einheit)).append("</tspan></text>");
    }

    static String text(Double wert, int stellen, String einheit) {
        return wert == null ? "–"
                : (String.format(Locale.GERMANY, "%." + stellen + "f", wert) + " " + einheit).trim();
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
            .sch-rotor { fill: var(--muted); transform-origin: 115px 180px; transform-box: view-box;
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
            .sch.hk { max-width: 760px; margin-top: 14px; }
            .sch.hk .hk-raum, .sch.hk .hk-wert, .sch.hk .hk-links { text-anchor: end; }
            .sch.hk .hk-rechts { text-anchor: start; }
            .sch.hk .hk-wert { font-weight: 650; }
            .hk-kreis:not(.auf) text, .hk-kreis:not(.auf) .sch-wert { fill: var(--muted); }
            .hk-balken.vl { fill: color-mix(in srgb, var(--vorlauf) 55%, var(--bg)); }
            .hk-balken.rl { fill: color-mix(in srgb, var(--ruecklauf) 55%, var(--bg)); }
            .hk-zu { fill: none; stroke-width: 8; }
            .hk-zu.vl { stroke: color-mix(in srgb, var(--vorlauf) 45%, var(--bg)); }
            .hk-zu.rl { stroke: color-mix(in srgb, var(--ruecklauf) 45%, var(--bg)); }
            .hk-rohr { fill: none; stroke: var(--line); stroke-width: 8; }
            .hk-kreis.auf .hk-rohr { stroke: url(#hk-verlauf); stroke-opacity: 0.45; }
            .hk-ventil { fill: var(--card); stroke: var(--muted); stroke-width: 1.8; stroke-linejoin: round; }
            .hk-kreis.auf .hk-ventil { stroke: var(--vorlauf); }
            /* Points only while the pump of the circuits runs; the further open, the closer together */
            .hk-fluss { fill: none; stroke: url(#hk-verlauf); stroke-width: 3; stroke-linecap: round; opacity: 0; }
            .sch.kreis .hk-fluss { opacity: 1; }
            .hk-fluss.weit { stroke-dasharray: 1 35; }
            .hk-fluss.mittel { stroke-dasharray: 1 23; }
            .hk-fluss.dicht { stroke-dasharray: 1 11; }
            /* Pump of the circuits off: no water moves, pipes grey as in the drawing above; the valves keep their color */
            .sch.hk:not(.kreis) .hk-balken, .sch.hk:not(.kreis) .hk-zu { fill: var(--line); stroke: var(--line); }
            .sch.hk:not(.kreis) .hk-zu { fill: none; }
            .sch.hk:not(.kreis) .hk-kreis.auf .hk-rohr { stroke: var(--line); stroke-opacity: 1; }
            .hk-spur { fill: var(--off-bg); }
            .hk-stand { fill: var(--accent); }
            @keyframes hk-weit { to { stroke-dashoffset: -36; } }
            @keyframes hk-mittel { to { stroke-dashoffset: -24; } }
            @keyframes hk-dicht { to { stroke-dashoffset: -12; } }
            @keyframes sch-dreh { to { transform: rotate(360deg); } }
            @keyframes sch-fliess { to { stroke-dashoffset: -18; } }
            @media (prefers-reduced-motion: no-preference) {
              .sch.heizt .sch-rotor { animation: sch-dreh 2.4s linear infinite; }
              .sch.pumpe .sch-fluss { animation: sch-fliess 0.9s linear infinite; }
              .sch.kreis .sch-fluss.kreis { animation: sch-fliess 1.5s linear infinite; }
              .sch.kreis .hk-fluss.weit { animation: hk-weit 3s linear infinite; }
              .sch.kreis .hk-fluss.mittel { animation: hk-mittel 2s linear infinite; }
              .sch.kreis .hk-fluss.dicht { animation: hk-dicht 1s linear infinite; }
            }
            """;
}
