package nrw.andresen.stbl.services;

import nrw.andresen.stbl.services.can.ValueContainer;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * HTML status page, values are grouped in cards
 */
public class StatusPage {

    // Values older than this are marked as outdated
    private static final Duration MAX_AGE = Duration.ofSeconds(150);
    private static final Locale GERMAN = Locale.GERMANY;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM.yy, HH:mm:ss", GERMAN);
    private static final DateTimeFormatter SHORT_TIME = DateTimeFormatter.ofPattern("HH:mm", GERMAN);

    private final Clock clock;
    private final ZoneId zone;
    private final List<String> headerBadges = new ArrayList<>();
    private final List<Item> kpis = new ArrayList<>();
    private final List<Bereich> bereiche = new ArrayList<>();
    // Last added KPI, row or pill, formula() refers to it
    private Item last;
    private boolean hasHistory;
    private boolean verlauf = true;
    // Links in the header: text and relative address
    private final List<String[]> nav = new ArrayList<>();
    private boolean hasTooltip;
    // Frame with tabs and signals instead of the old header, null for the old header
    private String kopf;
    private String titel = "Wärmepumpe";
    // Blocks of own HTML between the header and the cards, e.g. the state of the heat pump and charts
    private final List<String> oben = new ArrayList<>();

    public StatusPage() {
        this(Clock.systemDefaultZone());
    }

    public StatusPage(Clock clock) {
        this.clock = clock;
        this.zone = clock.getZone();
    }

    /**
     * Group of cards; a fixed one is always shown, the others can be folded and remember their state in the browser
     */
    private static class Bereich {
        final String titel;
        final String zusammenfassung;
        final boolean klappbar;
        final boolean erzwingen;
        final List<Card> cards = new ArrayList<>();
        // Two equal columns instead of as many as fit, e.g. two cards above a wide one
        boolean zweiSpalten;
        // Anchor of the area, e.g. "system" for anlage#system
        String id;

        Bereich(String titel, String zusammenfassung, boolean klappbar, boolean erzwingen) {
            this.titel = titel;
            this.zusammenfassung = zusammenfassung;
            this.klappbar = klappbar;
            this.erzwingen = erzwingen;
        }
    }

    private static class Card {
        final String title;
        // Rows and notes in their order
        final List<Object> content = new ArrayList<>();
        final List<Item> pills = new ArrayList<>();
        // Spans the whole width, e.g. for a wide table
        boolean breit;

        Card(String title) {
            this.title = title;
        }
    }

    /**
     * KPI, row or pill, rendered at the end so a formula can still be added
     */
    private static class Item {
        String label;
        String unit;
        int decimals;
        String series;
        ValueContainer<Double> value;
        ValueContainer<Boolean> state;
        Duration maxAge;
        // Explanation of the value and, for calculated values, the formula
        String info;
        String formula;
        // Text instead of a number, e.g. the firmware version
        String text;
        // Shown instead of "keine Daten" if the value is missing, e.g. "aus"
        String ersatz;
        // ok, achtung, warn or neutral: the text is shown as a colored mark
        String art;
    }

    private Card current() {
        if (bereiche.isEmpty() || bereiche.get(bereiche.size() - 1).cards.isEmpty()) {
            throw new IllegalStateException("card() has to be called first");
        }
        List<Card> cards = bereiche.get(bereiche.size() - 1).cards;
        return cards.get(cards.size() - 1);
    }

    /**
     * The current area shows its cards in two equal columns, one column on a narrow screen
     */
    public StatusPage zweiSpalten() {
        if (bereiche.isEmpty()) {
            throw new IllegalStateException("bereich() has to be called first");
        }
        bereiche.get(bereiche.size() - 1).zweiSpalten = true;
        return this;
    }

    /**
     * The current card spans the whole width
     */
    public StatusPage breit() {
        current().breit = true;
        return this;
    }

    /**
     * Area that is always shown, the following cards belong to it
     */
    public StatusPage bereich(String titel) {
        bereiche.add(new Bereich(titel, null, false, false));
        return this;
    }

    /**
     * Area that is always shown, with an anchor so that links can lead to it, e.g. anlage#system
     */
    public StatusPage bereich(String titel, String id) {
        Bereich bereich = new Bereich(titel, null, false, false);
        bereich.id = id;
        bereiche.add(bereich);
        return this;
    }

    /**
     * Frame with tabs and signals (see Rahmen) instead of the old header
     *
     * @param titel title of the browser tab
     */
    public StatusPage kopf(String kopf, String titel) {
        this.kopf = kopf;
        this.titel = titel;
        return this;
    }

    /**
     * Block of own HTML between the header and the cards
     */
    public StatusPage oben(String html) {
        oben.add(html);
        return this;
    }

    /**
     * Includes the dialog with the course of a value, for own blocks with data-series
     */
    public StatusPage verlaufDialog() {
        hasHistory |= verlauf;
        hasTooltip = true;
        return this;
    }

    /**
     * Area that can be folded, closed at first; the browser remembers whether it was opened
     *
     * @param zusammenfassung short state shown next to the title, e.g. "alles OK"
     * @param erzwingen       open it in any case, e.g. when there is a problem
     */
    public StatusPage bereichKlappbar(String titel, String zusammenfassung, boolean erzwingen) {
        bereiche.add(new Bereich(titel, zusammenfassung, true, erzwingen));
        return this;
    }

    /**
     * Starts a folded list within the card, e.g. all entries of the fault list, ended by detailsEnde()
     */
    public StatusPage details(String titel) {
        Card card = current();
        card.content.add("<details class=\"mehr\" data-id=\"" + attr(card.title + "/" + titel) + "\"><summary>"
                + attr(titel) + "</summary>");
        return this;
    }

    public StatusPage detailsEnde() {
        current().content.add("</details>");
        return this;
    }

    /**
     * Badge in the header, e.g. the compressor state
     */
    public StatusPage badge(String onText, String offText, Callable<ValueContainer<Boolean>> value) {
        return badge(onText, offText, null, value);
    }

    /**
     * Badge in the header with an explanation as tooltip
     */
    public StatusPage badge(String onText, String offText, String erklaerung,
                            Callable<ValueContainer<Boolean>> value) {
        ValueContainer<Boolean> container = call(value);
        if (container == null) {
            headerBadges.add("<span class=\"badge unknown\">" + badgeText(offText + " unbekannt", erklaerung)
                    + "</span>");
        } else {
            boolean on = container.getValue();
            headerBadges.add("<span class=\"badge " + (on ? "on" : "off") + "\"><span class=\"dot\"></span>"
                    + badgeText(on ? onText : offText, erklaerung) + "</span>");
        }
        return this;
    }

    /**
     * Badge only while the state is on, e.g. a defrost; nothing if it is off or unknown
     */
    public StatusPage badgeWennAn(String text, Callable<ValueContainer<Boolean>> value) {
        return badgeWennAn(text, null, value);
    }

    /**
     * Badge only while the state is on, with an explanation as tooltip
     */
    public StatusPage badgeWennAn(String text, String erklaerung, Callable<ValueContainer<Boolean>> value) {
        ValueContainer<Boolean> container = call(value);
        if (container != null && container.getValue()) {
            headerBadges.add("<span class=\"badge on\"><span class=\"dot\"></span>" + badgeText(text, erklaerung)
                    + "</span>");
        }
        return this;
    }

    private static String mitErklaerung(String text, Map<String, String> erklaerungen) {
        String erklaerung = erklaerungen.get(text);
        if (erklaerung == null) {
            return attr(text);
        }
        return "<span class=\"calc\" data-tip=\"" + attr(erklaerung) + "\" tabindex=\"0\">" + attr(text)
                + "<span class=\"info\" aria-hidden=\"true\">ⓘ</span></span>";
    }

    private String badgeText(String text, String erklaerung) {
        if (erklaerung == null) {
            return attr(text);
        }
        hasTooltip = true;
        return "<span class=\"calc\" data-tip=\"" + attr(erklaerung) + "\" tabindex=\"0\">" + attr(text)
                + "<span class=\"info\" aria-hidden=\"true\">ⓘ</span></span>";
    }

    /**
     * Badge with a text, warn shows it as a problem, otherwise as fine
     */
    public StatusPage hinweis(String text, boolean warn) {
        headerBadges.add("<span class=\"badge " + (warn ? "warn" : "ok") + "\"><span class=\"dot\"></span>"
                + attr(text) + "</span>");
        return this;
    }

    public StatusPage kpi(String label, String unit, int decimals, Callable<ValueContainer<Double>> value) {
        return kpi(label, unit, decimals, null, value);
    }

    /**
     * KPI whose value is stored in InfluxDB as WP_series, a click shows its course
     */
    public StatusPage kpi(String label, String unit, int decimals, String series,
                          Callable<ValueContainer<Double>> value) {
        kpis.add(item(label, unit, decimals, series, call(value), MAX_AGE));
        return this;
    }

    public StatusPage card(String title) {
        if (bereiche.isEmpty()) {
            bereiche.add(new Bereich(null, null, false, false));
        }
        bereiche.get(bereiche.size() - 1).cards.add(new Card(title));
        return this;
    }

    public StatusPage row(String label, String unit, int decimals, Callable<ValueContainer<Double>> value) {
        return row(label, unit, decimals, null, value, MAX_AGE);
    }

    /**
     * Row for a value which is requested less often, it is marked as outdated only after maxAge
     */
    public StatusPage row(String label, String unit, int decimals, Callable<ValueContainer<Double>> value,
                          Duration maxAge) {
        return row(label, unit, decimals, null, value, maxAge);
    }

    /**
     * Row whose value is stored in InfluxDB as WP_series, a click shows its course
     */
    public StatusPage row(String label, String unit, int decimals, String series,
                          Callable<ValueContainer<Double>> value) {
        return row(label, unit, decimals, series, value, MAX_AGE);
    }

    public StatusPage row(String label, String unit, int decimals, String series,
                          Callable<ValueContainer<Double>> value, Duration maxAge) {
        current().content.add(item(label, unit, decimals, series, call(value), maxAge));
        return this;
    }

    /**
     * Row with a text, e.g. a version or a time, "–" if the text is missing
     */
    /**
     * Text shown as colored mark, e.g. "keine" warnings in green
     *
     * @param art ok, achtung, warn or neutral
     */
    public StatusPage textArt(String label, String text, String art) {
        text(label, text);
        last.art = art;
        return this;
    }

    public StatusPage text(String label, String text) {
        Item item = new Item();
        item.label = label;
        item.text = text == null || text.isBlank() ? "–" : text;
        current().content.add(item);
        last = item;
        return this;
    }

    public StatusPage pill(String label, Callable<ValueContainer<Boolean>> value) {
        Item pill = new Item();
        pill.label = label;
        pill.state = call(value);
        current().pills.add(pill);
        last = pill;
        return this;
    }

    /**
     * Formula of the value calculated by the service, shown as tooltip of the last added KPI, row or pill and in
     * the course dialog
     */
    public StatusPage formula(String text) {
        lastItem().formula = text;
        hasTooltip = true;
        return this;
    }

    /**
     * Explanation of the last added KPI, row or pill, shown as tooltip and in the course dialog
     */
    public StatusPage info(String text) {
        lastItem().info = text;
        hasTooltip = true;
        return this;
    }

    /**
     * Text shown instead of "keine Daten" when the last added KPI or row has no value
     */
    public StatusPage ersatz(String text) {
        lastItem().ersatz = text;
        return this;
    }

    private Item lastItem() {
        if (last == null) {
            throw new IllegalStateException("kpi(), row(), text() or pill() has to be called first");
        }
        return last;
    }

    /**
     * Table with a header row, the texts are escaped; the first column is a label, the others are right aligned
     */
    public StatusPage table(List<String> kopf, List<List<String>> zeilen) {
        return table(kopf, zeilen, false);
    }

    public StatusPage table(List<String> kopf, List<List<String>> zeilen, boolean stapeln) {
        return table(kopf, zeilen, stapeln, Map.of());
    }

    /**
     * Table; stapeln shows each row as a block with the column names on a narrow screen instead of a wide table
     */
    /**
     * Table with explanations as tooltip for column heads and the labels in the first column, keyed by their text
     */
    public StatusPage table(List<String> kopf, List<List<String>> zeilen, boolean stapeln,
                            Map<String, String> erklaerungen) {
        if (!erklaerungen.isEmpty()) {
            hasTooltip = true;
        }
        StringBuilder html = new StringBuilder("<div class=\"tbl" + (stapeln ? " stapeln" : "")
                + "\"><table><thead><tr>");
        kopf.forEach(spalte -> html.append("<th>").append(mitErklaerung(spalte, erklaerungen)).append("</th>"));
        html.append("</tr></thead><tbody>");
        for (List<String> zeile : zeilen) {
            html.append("<tr>");
            for (int i = 0; i < zeile.size(); i++) {
                html.append("<td data-label=\"").append(i < kopf.size() ? attr(kopf.get(i)) : "").append("\">")
                        .append(i == 0 ? mitErklaerung(zeile.get(i), erklaerungen) : attr(zeile.get(i)))
                        .append("</td>");
            }
            html.append("</tr>");
        }
        current().content.add(html.append("</tbody></table></div>").toString());
        return this;
    }

    /**
     * Adds a link in the header to another page of the service, e.g. the configuration
     *
     * @param ziel relative address, so it also works behind a reverse proxy with a path
     */
    public StatusPage navigation(String text, String ziel) {
        nav.add(new String[]{text, ziel});
        return this;
    }

    /**
     * The values added after this call are not clickable: without InfluxDB there is no course to show
     */
    public StatusPage ohneVerlauf() {
        verlauf = false;
        return this;
    }

    public StatusPage note(String text) {
        current().content.add("<p class=\"note\">" + text + "</p>");
        return this;
    }

    private Item item(String label, String unit, int decimals, String series, ValueContainer<Double> value,
                      Duration maxAge) {
        Item item = new Item();
        item.label = label;
        item.unit = unit;
        item.decimals = decimals;
        item.series = verlauf ? series : null;
        item.value = value;
        item.maxAge = maxAge;
        hasHistory |= item.series != null;
        last = item;
        return item;
    }

    private String renderKpi(Item kpi) {
        return "<div class=\"kpi\"" + history(kpi) + "><div class=\"label\">" + label(kpi) + "</div>"
                + "<div class=\"value\"><span class=\"num\">" + number(kpi)
                + unit(kpi.value, kpi.unit) + "</span></div>" + age(kpi.value, kpi.maxAge) + "</div>";
    }

    private String renderRow(Item row) {
        if (row.text != null) {
            return "<div class=\"row\"><span class=\"label\">" + label(row) + "</span><span class=\"value\">"
                    + (row.art == null ? attr(row.text) : "<span class=\"wert-art " + attr(row.art) + "\">"
                    + attr(row.text) + "</span>") + "</span></div>";
        }
        return "<div class=\"row\"" + history(row) + "><span class=\"label\">" + label(row) + "</span>"
                + "<span class=\"value\"><span class=\"num\">" + number(row)
                + unit(row.value, row.unit) + "</span>" + age(row.value, row.maxAge) + "</span></div>";
    }

    private String renderPill(Item pill) {
        String state = pill.state == null ? "unknown" : (pill.state.getValue() ? "on" : "off");
        String text = pill.state == null ? "–" : (pill.state.getValue() ? "an" : "aus");
        return "<span class=\"pill " + state + "\"><span class=\"dot\"></span>" + label(pill) + " <b>" + text
                + "</b></span>";
    }

    /**
     * Label with explanation and formula as tooltip. Without course the label can be focused, so a tap shows it on a
     * phone.
     */
    private static String label(Item item) {
        if (item.info == null && item.formula == null) {
            return item.label;
        }
        return "<span class=\"calc\" data-tip=\"" + attr(tooltip(item)) + "\""
                + (item.series == null ? " tabindex=\"0\"" : "") + ">" + item.label
                + "<span class=\"info\" aria-hidden=\"true\">ⓘ</span></span>";
    }

    private static String tooltip(Item item) {
        if (item.formula == null) {
            return item.info;
        }
        String formula = "Berechnung: " + item.formula;
        return item.info == null ? formula : item.info + "\n" + formula;
    }

    /**
     * Attributes which make a row or KPI clickable, empty without series
     */
    private static String history(Item item) {
        if (item.series == null) {
            return "";
        }
        return " data-series=\"" + attr(item.series) + "\" data-label=\"" + attr(item.label) + "\" data-unit=\""
                + attr(item.unit) + "\" data-decimals=\"" + item.decimals + "\""
                + (item.info == null ? "" : " data-info=\"" + attr(item.info) + "\"")
                + (item.formula == null ? "" : " data-formula=\"" + attr(item.formula) + "\"")
                + " role=\"button\" tabindex=\"0\"";
    }

    private static String attr(String text) {
        return text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\n", "&#10;");
    }

    private static <T> T call(Callable<T> value) {
        try {
            return value.call();
        } catch (Exception e) {
            return null;
        }
    }

    private String number(Item item) {
        ValueContainer<Double> container = item.value;
        int decimals = item.decimals;
        if (container == null) {
            return "<span class=\"missing\">" + (item.ersatz == null ? "keine Daten" : attr(item.ersatz)) + "</span>";
        }
        DecimalFormat format = new DecimalFormat(decimals == 0 ? "#,##0" : "#,##0." + "0".repeat(decimals),
                DecimalFormatSymbols.getInstance(GERMAN));
        return format.format(container.getValue());
    }

    private static String unit(ValueContainer<?> container, String unit) {
        return container == null || unit.isEmpty() ? "" : "<span class=\"unit\">" + unit + "</span>";
    }

    private String age(ValueContainer<?> container, Duration maxAge) {
        if (container == null) {
            return "";
        }
        Duration age = Duration.between(container.getTimestamp(), clock.instant());
        if (age.compareTo(maxAge) <= 0) {
            return "";
        }
        return "<span class=\"stale\" title=\"Zuletzt empfangen " + TIME.format(container.getTimestamp().atZone(zone))
                + "\">seit " + SHORT_TIME.format(container.getTimestamp().atZone(zone)) + "</span>";
    }

    private void bereiche(StringBuilder html) {
        for (Bereich bereich : bereiche) {
            if (bereich.klappbar) {
                html.append("<details class=\"bereich\" data-id=\"").append(attr(bereich.titel)).append("\"")
                        .append(bereich.erzwingen ? " open data-erzwingen" : "").append("><summary><span>")
                        .append(attr(bereich.titel)).append("</span>")
                        .append(bereich.zusammenfassung == null ? ""
                                : "<span class=\"zusammenfassung\">" + attr(bereich.zusammenfassung) + "</span>")
                        .append("</summary>");
            } else if (bereich.titel != null) {
                html.append("<h2 class=\"bereich-titel\"").append(bereich.id == null ? ""
                        : " id=\"" + attr(bereich.id) + "\"").append(">").append(attr(bereich.titel)).append("</h2>");
            }
            html.append("<section class=\"cards").append(bereich.zweiSpalten ? " zwei" : "").append("\">");
            for (Card card : bereich.cards) {
                html.append("<article class=\"card").append(card.breit ? " breit" : "").append("\"><h2>")
                        .append(card.title).append("</h2>");
                if (!card.pills.isEmpty()) {
                    html.append("<div class=\"pills\">");
                    card.pills.forEach(pill -> html.append(renderPill(pill)));
                    html.append("</div>");
                }
                for (Object content : card.content) {
                    html.append(content instanceof Item row ? renderRow(row) : content);
                }
                html.append("</article>");
            }
            html.append("</section>").append(bereich.klappbar ? "</details>" : "");
        }
    }

    /**
     * Only the areas with their cards, to be put into another page that has the base styles, e.g. the configuration
     */
    public String renderBereiche() {
        StringBuilder html = new StringBuilder();
        if (hasTooltip) {
            html.append("<style>").append(TOOLTIP_CSS).append("</style>");
        }
        bereiche(html);
        return html.toString();
    }

    public String render() {
        StringBuilder html = new StringBuilder();
        html.append("<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
                // The scripts update the page in place, the meta refresh is only the fallback without JavaScript
                .append(AKTUALISIEREN)
                .append("<title>").append(attr(titel)).append("</title><style>").append(CSS)
                .append(hasTooltip ? TOOLTIP_CSS : "").append(hasHistory ? HISTORY_CSS : "")
                .append("</style></head><body data-aktualisieren=\"20\"><main>");

        if (kopf != null) {
            html.append(kopf);
        } else {
            html.append("<header><div><h1>Wärmepumpe</h1><p class=\"sub\">Stand ")
                    .append(TIME.format(Instant.now(clock).atZone(zone)))
                    .append(" · aktualisiert alle 20 s")
                    .append(nav.stream().map(link -> " · <a class=\"nav\" href=\"" + attr(link[1]) + "\">"
                            + attr(link[0]) + "</a>").collect(Collectors.joining()))
                    .append("</p></div><div class=\"badges\">");
            headerBadges.forEach(html::append);
            html.append("</div></header>");
        }
        oben.forEach(html::append);
        if (!kpis.isEmpty()) {
            html.append("<section class=\"kpis\">");
            kpis.forEach(kpi -> html.append(renderKpi(kpi)));
            html.append("</section>");
        }
        bereiche(html);
        if (html.indexOf(" ≈") >= 0) {
            html.append("<p class=\"note legende\">≈ vom Dienst berechnet oder geschätzt; Formel und Herkunft stehen "
                    + "im ⓘ.</p>");
        }
        html.append("</main><script>").append(BEREICH_SCRIPT).append("</script>");
        if (hasHistory) {
            html.append(HISTORY_DIALOG).append("<script>").append(HISTORY_SCRIPT).append("</script>");
        }
        html.append("</body></html>");
        return html.toString();
    }

    // Restores the folded areas and lists after the reload every 20 s, an area opened because of a problem stays open
    private static final String BEREICH_SCRIPT = """
            document.querySelectorAll('details[data-id]').forEach(d => {
              const key = d.className + ':' + d.dataset.id;
              try {
                const offen = localStorage.getItem(key);
                if (offen !== null && !d.hasAttribute('data-erzwingen')) d.open = offen === '1';
              } catch (e) { }
              d.addEventListener('toggle', () => { try { localStorage.setItem(key, d.open ? '1' : '0'); } catch (e) { } });
            });""";

    // Updates the page in place instead of reloading it (static/js/aktualisieren.js, interval from data-aktualisieren
    // on the body), keeps scroll position, tooltips, folded areas and the course dialog; plain refresh without script
    static final String AKTUALISIEREN = "<noscript><meta http-equiv=\"refresh\" content=\"20\"></noscript>"
            + "<script src=\"/js/idiomorph-0.7.4.min.js\" defer></script><script src=\"/js/aktualisieren.js\" defer>"
            + "</script>";

    private static final String TOOLTIP_CSS = """
            .calc { position: relative; cursor: help; outline: none; }
            .calc .info { margin-left: 4px; font-size: 0.85em; color: var(--accent); opacity: 0.8; }
            .calc:hover::after, .calc:focus::after { content: attr(data-tip); position: absolute; left: 0;
              top: calc(100% + 4px); z-index: 10; width: max-content; max-width: min(340px, 80vw);
              white-space: pre-line; padding: 6px 10px; border-radius: 8px; border: 1px solid var(--line);
              background: var(--card); color: var(--text); font-size: 12px; font-weight: 400; line-height: 1.4;
              text-transform: none; letter-spacing: 0; text-align: left; white-space: pre-line;
              box-shadow: 0 4px 14px rgb(0 0 0 / 0.15); }
            .pill .calc:hover::after, .pill .calc:focus::after { top: calc(100% + 8px); }
            .badge .calc:hover::after, .badge .calc:focus::after { top: calc(100% + 10px); left: auto; right: 0; }
            @media (max-width: 640px) {
              .badge .calc:hover::after, .badge .calc:focus::after { left: 0; right: auto; }
            }
            """;

    private static final String HISTORY_DIALOG = """
            <dialog id="verlauf" aria-labelledby="v-title">
              <div class="v-head"><div><h3 id="v-title"></h3><p class="sub" id="v-sub"></p><p class="v-info" id="v-info" hidden></p><p class="v-formula" id="v-formula" hidden></p></div>
              <button type="button" class="v-close" aria-label="Schließen">×</button></div>
              <div class="v-ranges" role="group" aria-label="Zeitbereich">
                <button type="button" data-range="6h">6 h</button><button type="button" data-range="24h">24 h</button>
                <button type="button" data-range="7d">7 Tage</button><button type="button" data-range="30d">30 Tage</button>
                <button type="button" data-range="1y">1 Jahr</button>
              </div>
              <div id="v-chart" class="v-chart"></div>
              <div id="v-stats" class="v-stats"></div>
            </dialog>""";

    private static final String HISTORY_CSS = """
            [data-series] { cursor: pointer; }
            [data-series] .num { text-decoration: underline dotted var(--muted); text-underline-offset: 4px; }
            .row[data-series]:hover .num, .kpi[data-series]:hover .num, [data-series]:focus-visible .num {
              color: var(--accent); text-decoration-color: var(--accent); }
            [data-series]:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; border-radius: 6px; }
            dialog#verlauf { width: min(760px, calc(100vw - 32px)); max-width: none; padding: 16px 16px 12px;
              border: 1px solid var(--line); border-radius: 14px; background: var(--card); color: var(--text); }
            dialog#verlauf::backdrop { background: rgb(0 0 0 / 0.45); }
            .v-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; }
            .v-head h3 { margin: 0; font-size: 18px; }
            .v-info { margin: 4px 0 0; font-size: 12px; color: var(--text); }
            .v-formula { margin: 4px 0 0; font-size: 12px; color: var(--text); }
            .v-formula::before { content: "Berechnung: "; color: var(--muted); }
            .v-close { border: 0; background: var(--off-bg); color: var(--text); width: 32px; height: 32px;
              border-radius: 50%; font-size: 20px; line-height: 1; cursor: pointer; flex: none; }
            .v-ranges { display: inline-flex; flex-wrap: wrap; gap: 2px; margin-top: 10px; padding: 3px;
              border-radius: 10px; background: var(--off-bg); }
            .v-ranges button { border: 0; background: none; color: var(--muted); font: inherit; font-size: 13px;
              padding: 5px 12px; border-radius: 8px; cursor: pointer; }
            .v-ranges button:hover { color: var(--text); }
            .v-ranges button[aria-pressed="true"] { background: var(--card); color: var(--text); font-weight: 600;
              box-shadow: 0 1px 3px rgb(0 0 0 / 0.15); }
            .v-ranges button:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }
            .v-chart { position: relative; margin-top: 10px; min-height: 260px; }
            .v-chart svg { display: block; width: 100%; height: 260px; touch-action: none; }
            .v-chart .msg { display: grid; place-items: center; height: 260px; color: var(--muted); }
            .v-chart .grid { stroke: var(--line); stroke-width: 1; }
            .v-chart .axis { fill: var(--muted); font-size: 11px; font-variant-numeric: tabular-nums; }
            .v-chart .line { fill: none; stroke: var(--accent); stroke-width: 2; stroke-linejoin: round;
              stroke-linecap: round; }
            .v-chart .cursor { stroke: var(--muted); stroke-width: 1; }
            .v-chart .dot { fill: var(--accent); stroke: var(--card); stroke-width: 2; }
            .v-tip { position: absolute; top: 4px; pointer-events: none; background: var(--card);
              border: 1px solid var(--line); border-radius: 8px; padding: 3px 8px; font-size: 13px;
              white-space: nowrap; font-variant-numeric: tabular-nums; box-shadow: 0 2px 8px rgb(0 0 0 / 0.12); }
            .v-stats { display: flex; flex-wrap: wrap; gap: 6px 18px; padding-top: 8px; font-size: 13px;
              color: var(--muted); font-variant-numeric: tabular-nums; }
            .v-stats b { color: var(--text); font-weight: 600; }
            """;

    private static final String HISTORY_SCRIPT = """
            (() => {
              const dlg = document.getElementById('verlauf');
              const chart = document.getElementById('v-chart');
              const stats = document.getElementById('v-stats');
              const NS = 'http://www.w3.org/2000/svg', H_MS = 3600e3, D_MS = 24 * H_MS;
              // Same ranges and mean windows as StblController.HISTORY_RANGES
              const RANGES = {
                '6h':  { ms: 6 * H_MS,   text: 'Letzte 6 Stunden, Mittel über 1 min',  axis: 'hours', step: 1, narrow: 2 },
                '24h': { ms: D_MS,       text: 'Letzte 24 Stunden, Mittel über 2 min', axis: 'hours', step: 3, narrow: 6 },
                '7d':  { ms: 7 * D_MS,   text: 'Letzte 7 Tage, Mittel über 15 min',    axis: 'days', step: 1, narrow: 2 },
                '30d': { ms: 30 * D_MS,  text: 'Letzte 30 Tage, Stundenmittel',         axis: 'days', step: 5, narrow: 10 },
                '1y':  { ms: 365 * D_MS, text: 'Letztes Jahr, Mittel über 12 h',        axis: 'months', step: 1, narrow: 2 }
              };
              let current = null, range = '24h', request = 0;
              try { if (RANGES[localStorage.getItem('verlaufBereich')]) range = localStorage.getItem('verlaufBereich'); }
              catch (e) { }

              dlg.querySelector('.v-close').addEventListener('click', () => dlg.close());
              dlg.addEventListener('click', e => { if (e.target === dlg) dlg.close(); });
              dlg.querySelectorAll('.v-ranges button').forEach(b => b.addEventListener('click', () => {
                range = b.dataset.range;
                try { localStorage.setItem('verlaufBereich', range); } catch (e) { }
                load();
              }));

              const fmt = d => new Intl.NumberFormat('de-DE', { minimumFractionDigits: d, maximumFractionDigits: d });
              const pad = n => String(n).padStart(2, '0');
              const hhmm = d => pad(d.getHours()) + ':' + pad(d.getMinutes());
              const ddmm = d => pad(d.getDate()) + '.' + pad(d.getMonth() + 1) + '.';
              const MONTHS = ['Jan', 'Feb', 'Mär', 'Apr', 'Mai', 'Jun', 'Jul', 'Aug', 'Sep', 'Okt', 'Nov', 'Dez'];
              const tipTime = (ms, r) => {
                const d = new Date(ms);
                if (r.axis === 'hours') return hhmm(d) + ' Uhr';
                if (r.axis === 'days') return ddmm(d) + ' ' + hhmm(d);
                return ddmm(d) + String(d.getFullYear()).slice(2);
              };
              const el = (name, attrs, parent) => {
                const e = document.createElementNS(NS, name);
                for (const k in attrs) e.setAttribute(k, attrs[k]);
                if (parent) parent.appendChild(e);
                return e;
              };
              const message = text => { chart.innerHTML = '<div class="msg"></div>'; chart.firstChild.textContent = text; };

              function niceStep(span) {
                const raw = span / 4, mag = Math.pow(10, Math.floor(Math.log10(raw))), n = raw / mag;
                return (n <= 1 ? 1 : n <= 2 ? 2 : n <= 2.5 ? 2.5 : n <= 5 ? 5 : 10) * mag;
              }

              // Time axis: full hours, local midnights or first days of a month
              function ticks(r, start, end, narrow) {
                const step = narrow ? r.narrow : r.step, out = [], d = new Date(start);
                if (r.axis === 'hours') {
                  d.setMinutes(0, 0, 0);
                  while (d.getTime() < start || d.getHours() % step) d.setHours(d.getHours() + 1);
                  for (; d.getTime() <= end; d.setHours(d.getHours() + step)) out.push([d.getTime(), hhmm(d)]);
                } else if (r.axis === 'days') {
                  d.setHours(0, 0, 0, 0);
                  if (d.getTime() < start) d.setDate(d.getDate() + 1);
                  // Count back from today so the newest day is always labelled
                  const days = Math.floor((new Date(end).setHours(0, 0, 0, 0) - d.getTime()) / D_MS + 0.5);
                  d.setDate(d.getDate() + days % step);
                  for (; d.getTime() <= end; d.setDate(d.getDate() + step)) out.push([d.getTime(), ddmm(d)]);
                } else {
                  d.setHours(0, 0, 0, 0); d.setDate(1);
                  if (d.getTime() < start) d.setMonth(d.getMonth() + 1);
                  for (; d.getTime() <= end; d.setMonth(d.getMonth() + step)) out.push([d.getTime(), MONTHS[d.getMonth()]]);
                }
                return out;
              }

              function draw(data, unit, decimals, r) {
                const t = data.time, v = data.value, n = t.length;
                if (!n) { message('Keine Daten in diesem Zeitraum.'); stats.textContent = ''; return; }
                const W = Math.max(chart.clientWidth, 280), H = 260, L = 52, R = 12, T = 12, B = 26;
                const end = Date.now(), start = end - r.ms;
                let lo = Math.min(...v), hi = Math.max(...v);
                if (hi - lo < 1e-9) { lo -= 1; hi += 1; }
                const step = niceStep(hi - lo);
                lo = Math.floor(lo / step) * step; hi = Math.ceil(hi / step) * step;
                const x = ms => L + (ms - start) / (end - start) * (W - L - R);
                const y = val => T + (hi - val) / (hi - lo) * (H - T - B);
                chart.innerHTML = '';
                const svg = el('svg', { viewBox: `0 0 ${W} ${H}`, role: 'img' }, chart);
                const tickDec = Math.max(0, Math.min(3, -Math.floor(Math.log10(step) + 1e-9)));
                for (let val = lo; val <= hi + step / 2; val += step) {
                  el('line', { x1: L, x2: W - R, y1: y(val), y2: y(val), class: 'grid' }, svg);
                  el('text', { x: L - 6, y: y(val) + 4, 'text-anchor': 'end', class: 'axis' }, svg)
                    .textContent = fmt(tickDec).format(val);
                }
                for (const [ms, label] of ticks(r, start, end, W < 480)) {
                  const tx = x(ms);
                  el('line', { x1: tx, x2: tx, y1: T, y2: H - B, class: 'grid' }, svg);
                  el('text', { x: tx, y: H - 8, 'text-anchor': 'middle', class: 'axis' }, svg).textContent = label;
                }
                // Gap in the line where values are missing, settings are stored only once per hour
                const gaps = [];
                for (let i = 1; i < n; i++) gaps.push(t[i] - t[i - 1]);
                gaps.sort((a, b) => a - b);
                const maxGap = Math.max(r.ms / 144, 3 * (gaps.length ? gaps[gaps.length >> 1] : 0));
                let d = '';
                for (let i = 0; i < n; i++) {
                  d += (i === 0 || t[i] - t[i - 1] > maxGap ? 'M' : 'L') + x(t[i]).toFixed(1) + ' ' + y(v[i]).toFixed(1);
                }
                el('path', { d, class: 'line' }, svg);
                const cursor = el('line', { y1: T, y2: H - B, class: 'cursor', visibility: 'hidden' }, svg);
                const dot = el('circle', { r: 4, class: 'dot', visibility: 'hidden' }, svg);
                const tip = document.createElement('div');
                tip.className = 'v-tip'; tip.hidden = true; chart.appendChild(tip);
                const u = unit ? '\\u202f' + unit : '';
                svg.addEventListener('pointermove', e => {
                  const box = svg.getBoundingClientRect(), px = (e.clientX - box.left) * W / box.width;
                  const ms = start + (px - L) / (W - L - R) * (end - start);
                  let a = 0, b = n - 1;
                  while (b - a > 1) { const m = (a + b) >> 1; if (t[m] < ms) a = m; else b = m; }
                  const i = Math.abs(t[a] - ms) <= Math.abs(t[b] - ms) ? a : b;
                  const cx = x(t[i]), cy = y(v[i]);
                  cursor.setAttribute('x1', cx); cursor.setAttribute('x2', cx); cursor.setAttribute('visibility', 'visible');
                  dot.setAttribute('cx', cx); dot.setAttribute('cy', cy); dot.setAttribute('visibility', 'visible');
                  tip.textContent = tipTime(t[i], r) + ' · ' + fmt(decimals).format(v[i]) + u;
                  tip.hidden = false;
                  const left = cx / W * box.width;
                  tip.style.left = Math.min(Math.max(left - tip.offsetWidth / 2, 0), box.width - tip.offsetWidth) + 'px';
                });
                svg.addEventListener('pointerleave', () => {
                  tip.hidden = true; cursor.setAttribute('visibility', 'hidden'); dot.setAttribute('visibility', 'hidden');
                });
                const mean = v.reduce((s, a) => s + a, 0) / n;
                stats.innerHTML = '';
                [['Min', Math.min(...v)], ['Max', Math.max(...v)], ['Mittel', mean], ['Letzter Wert', v[n - 1]]]
                  .forEach(([k, val]) => {
                    const s = document.createElement('span'), b = document.createElement('b');
                    s.textContent = k + ' '; b.textContent = fmt(decimals).format(val) + u;
                    s.appendChild(b); stats.appendChild(s);
                  });
              }

              async function load() {
                const { series, unit } = current.dataset, decimals = +current.dataset.decimals, r = RANGES[range];
                const id = ++request;
                document.getElementById('v-sub').textContent = r.text;
                dlg.querySelectorAll('.v-ranges button')
                  .forEach(b => b.setAttribute('aria-pressed', String(b.dataset.range === range)));
                stats.textContent = '';
                message('Lade Verlauf …');
                try {
                  const res = await fetch('history/' + encodeURIComponent(series) + '?range=' + range,
                    { headers: { Accept: 'application/json' } });
                  if (!res.ok) throw new Error((await res.text()) || ('HTTP ' + res.status));
                  const data = await res.json();
                  // Ignore an older answer if the range was changed in the meantime
                  if (id === request) draw(data, unit, decimals, r);
                } catch (e) {
                  if (id === request) message('Verlauf nicht verfügbar: ' + e.message);
                }
              }

              function open(row) {
                current = row;
                document.getElementById('v-title').textContent = row.dataset.label;
                for (const key of ['info', 'formula']) {
                  const line = document.getElementById('v-' + key);
                  line.textContent = row.dataset[key] || '';
                  line.hidden = !row.dataset[key];
                }
                if (!dlg.open) dlg.showModal();
                load();
              }

              // On the document, so rows the update adds later open the course as well
              document.addEventListener('click', e => {
                const row = e.target.closest('[data-series]');
                if (row) open(row);
              });
              document.addEventListener('keydown', e => {
                const row = e.target.closest('[data-series]');
                if (row && (e.key === 'Enter' || e.key === ' ')) { e.preventDefault(); open(row); }
              });
            })();
            """;

    static final String CSS = """
            :root {
              --bg: #f4f5f2; --card: #ffffff; --text: #1d2321; --muted: #69726e; --line: #e4e7e2;
              --accent: #0f766e; --on: #15803d; --on-bg: #dcfce7; --off-bg: #eceeea; --stale: #b45309;
              --warn: #b91c1c; --warn-bg: #fee2e2;
              color-scheme: light;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --bg: #111514; --card: #1a201e; --text: #e6ebe8; --muted: #93a09a; --line: #2a3330;
                --accent: #5eead4; --on: #4ade80; --on-bg: #14532d; --off-bg: #252d2a; --stale: #fbbf24;
                --warn: #fca5a5; --warn-bg: #7f1d1d;
                color-scheme: dark;
              }
            }
            * { box-sizing: border-box; }
            body { margin: 0; background: var(--bg); color: var(--text);
              font: 15px/1.45 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
            main { max-width: 1600px; margin: 0 auto; padding: 28px 16px 40px; }
            header { display: flex; flex-wrap: wrap; gap: 12px 24px; align-items: flex-end;
              justify-content: space-between; margin-bottom: 20px; }
            h1 { margin: 0; font-size: 26px; letter-spacing: -0.01em; }
            .sub { margin: 2px 0 0; color: var(--muted); font-size: 13px; }
            .sub .nav { color: var(--accent); text-decoration: none; font-weight: 600; }
            .sub .nav:hover, .sub .nav:focus { text-decoration: underline; }
            .badges { display: flex; flex-wrap: wrap; gap: 8px; }
            .badge { display: inline-flex; align-items: center; gap: 8px; padding: 6px 12px; border-radius: 999px;
              font-weight: 600; font-size: 14px; background: var(--off-bg); color: var(--muted); }
            .badge.on { background: var(--on-bg); color: var(--on); }
            .dot { width: 8px; height: 8px; border-radius: 50%; background: currentColor; flex: none; }
            .badge.on .dot { box-shadow: 0 0 0 3px color-mix(in srgb, currentColor 25%, transparent); }
            .kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(150px, 100%), 1fr)); gap: 12px;
              margin-bottom: 16px; }
            .kpi { background: var(--card); border: 1px solid var(--line); border-radius: 14px; padding: 14px 16px; }
            .kpi .label { color: var(--muted); font-size: 13px; }
            .kpi .value { font-size: 28px; font-weight: 650; letter-spacing: -0.02em;
              font-variant-numeric: tabular-nums; margin-top: 2px; }
            .kpi .unit { font-size: 15px; font-weight: 500; color: var(--muted); margin-left: 4px; }
            .kpi .missing { font-size: 15px; }
            .cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(300px, 100%), 1fr)); gap: 12px; }
            .card { background: var(--card); border: 1px solid var(--line); border-radius: 14px; padding: 14px 16px 8px; }
            h2 { margin: 0 0 6px; font-size: 13px; text-transform: uppercase; letter-spacing: 0.06em;
              color: var(--accent); }
            .row { display: flex; justify-content: space-between; gap: 12px; padding: 7px 0;
              border-top: 1px solid var(--line); }
            .row:first-of-type { border-top: 0; }
            .row .label { color: var(--muted); }
            .row .value { font-weight: 600; font-variant-numeric: tabular-nums; text-align: right; }
            .row .unit { font-weight: 400; color: var(--muted); margin-left: 4px; }
            .missing { color: var(--muted); font-weight: 400; font-style: italic; }
            .stale { display: block; font-size: 12px; font-weight: 500; color: var(--stale); }
            .pills { display: flex; flex-wrap: wrap; gap: 6px; padding: 4px 0 10px; }
            .pill { display: inline-flex; align-items: center; gap: 6px; padding: 4px 10px; border-radius: 999px;
              font-size: 13px; background: var(--off-bg); color: var(--muted); }
            .pill b { font-weight: 600; }
            .pill.on { background: var(--on-bg); color: var(--on); }
            .note { margin: 4px 0 8px; font-size: 12px; color: var(--muted); }
            .badge.ok { background: var(--on-bg); color: var(--on); }
            .badge.warn { background: var(--warn-bg); color: var(--warn); }
            .bereich-titel, details.bereich > summary { margin: 22px 0 10px; font-size: 15px; font-weight: 650;
              color: var(--text); text-transform: none; letter-spacing: 0; }
            details.bereich > summary { display: flex; align-items: baseline; gap: 10px; cursor: pointer;
              list-style: none; padding: 10px 14px; border: 1px solid var(--line); border-radius: 12px;
              background: var(--card); }
            details.bereich > summary::-webkit-details-marker { display: none; }
            details.bereich > summary::before { content: "▸"; color: var(--accent); transition: transform 0.15s; }
            details.bereich[open] > summary::before { transform: rotate(90deg); }
            details.bereich[open] > summary { margin-bottom: 10px; }
            .zusammenfassung { font-size: 13px; font-weight: 400; color: var(--muted); }
            details.mehr > summary { cursor: pointer; color: var(--accent); font-size: 13px; padding: 6px 0; }
            .tbl { margin: 4px 0 8px; }
            .tbl table { width: 100%; border-collapse: collapse; font-size: 13px; font-variant-numeric: tabular-nums; }
            .tbl th { color: var(--muted); font-weight: 500; text-align: right; padding: 4px 6px;
              border-bottom: 1px solid var(--line); vertical-align: bottom; }
            .tbl td { text-align: right; padding: 5px 6px; border-top: 1px solid var(--line); white-space: nowrap; }
            .tbl th:first-child, .tbl td:first-child { text-align: left; padding-left: 0; }
            .tbl th .calc:hover::after, .tbl th .calc:focus::after { left: auto; right: 0; }
            .tbl th:first-child .calc:hover::after, .tbl th:first-child .calc:focus::after { left: 0; right: auto; }
            .card.breit { grid-column: 1 / -1; }
            .cards.zwei { grid-template-columns: repeat(2, minmax(0, 1fr)); }
            @media (max-width: 640px) { .cards.zwei { grid-template-columns: 1fr; } }
            @media (max-width: 600px) {
              .tbl.stapeln thead { display: none; }
              .tbl.stapeln table, .tbl.stapeln tbody, .tbl.stapeln tr { display: block; }
              .tbl.stapeln tr { padding: 8px 0; border-top: 1px solid var(--line); }
              .tbl.stapeln td { display: inline-block; border: 0; padding: 2px 14px 2px 0; text-align: left; }
              .tbl.stapeln td:first-child { display: block; font-weight: 600; }
              .tbl.stapeln td:not(:first-child)::before { content: attr(data-label) " "; color: var(--muted);
                font-weight: 400; }
            }
            """ + Rahmen.CSS + Uebersicht.CSS + Schema.CSS;
}
