package nrw.andresen.stbl.services;

import nrw.andresen.stbl.services.influx.InfluxController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Compares the days before and after a change of the setting Wärmebedarf: compressor starts (without the restarts
 * after a defrost), run time and heat per day, grouped by the daily mean of the outdoor temperature. The daily values are calculated from InfluxDB every 6
 * hours, only complete days are used.
 */
@Component
public class WaermebedarfVergleich {

    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    // Inverter power above this means the compressor runs, the same limit as in the analysis of the starts
    private static final double LAEUFT_AB_W = 50;
    // Values every 20 s give 4320 per day, days with gaps of the service are not used
    private static final int MIN_WERTE_PRO_TAG = 3456;
    // Bands of the daily mean outdoor temperature, above the last one the house hardly needs heat
    static final double[] BAENDER = {-5, 0, 5, 10, 15};
    private static final int TAGE_JE_ABFRAGE = 90;
    private static final int TAGE_JE_ABFRAGE_STROM = 20;
    // Rating of a setting: enough days on both sides, run time near a full day means the power is too low. A change of
    // the heat per day is only shown: in autumn the sun heats with, so October days need less heat than winter days
    // with the same daily mean, and that is no sign of a setting that is too low.
    static final int MIN_TAGE = 5;
    static final double MAX_LAUFZEIT_H = 22;
    static final double WAERME_TOLERANZ = 0.10;
    static final double STARTS_BESSER = 0.9;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,64}|°C");

    private final Logger logger = LoggerFactory.getLogger(WaermebedarfVergleich.class);
    @Autowired
    private InfluxController influx;
    private final String startEinstellung;
    private volatile LocalDate start;
    @Autowired(required = false)
    private Datenbeginn datenbeginn;
    private final String temperaturBucket;
    private final String temperaturEntity;
    private volatile List<Gruppe> gruppen = List.of();
    private volatile List<Tag> tage = List.of();
    private volatile Instant berechnet;

    /**
     * Values of one complete day
     */
    public record Tag(LocalDate datum, double aussentemp, int starts, double laufzeitH, double waermeKWh,
                      double waermebedarf, int abtauungen, double stromKWh) {

        public Tag(LocalDate datum, double aussentemp, int starts, double laufzeitH, double waermeKWh,
                   double waermebedarf, int abtauungen) {
            this(datum, aussentemp, starts, laufzeitH, waermeKWh, waermebedarf, abtauungen, 0);
        }
    }

    /**
     * Mean values of the days of one temperature band with one setting, bis is the last of these days
     */
    public record Gruppe(String band, double waermebedarf, int tage, double aussentemp, double startsProTag,
                         double laufzeitProTag, double laufzeitProStart, double waermeProTag, double leistungKW,
                         LocalDate bis, double abtauungenProTag) {
    }

    /**
     * @param start            first day of the comparison
     * @param temperaturBucket bucket of the outdoor temperature, empty for the bucket of the service
     * @param temperaturEntity Home Assistant entity of the outdoor temperature (measurement °C), empty for the
     *                         value WP_Aussentemp of the heat pump, which is stored only since 2026-09-12
     */
    public WaermebedarfVergleich(@Value("${auswertung.start:}") String start,
                                 @Value("${auswertung.aussentemp.bucket:}") String temperaturBucket,
                                 @Value("${auswertung.aussentemp.entity:}") String temperaturEntity) {
        this.startEinstellung = start;
        this.start = Datenbeginn.ersterTag(start);
        this.temperaturBucket = temperaturBucket;
        this.temperaturEntity = temperaturEntity;
    }

    /**
     * Calculates the comparison one minute after the start and then every 6 hours, takes about half a minute
     */
    @Scheduled(initialDelay = 60000, fixedRate = 6 * 3600000)
    public void berechnen() {
        if (!influx.isAktiv()) {
            return;
        }
        try {
            if (datenbeginn != null) {
                start = datenbeginn.ab(startEinstellung, start);
            }
            tage = tage(start.atStartOfDay(ZONE).toInstant(), LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant());
            gruppen = vergleich(tage);
            berechnet = Instant.now();
        } catch (Exception e) {
            logger.warn("Comparison of the setting Waermebedarf failed: " + e.getMessage());
        }
    }

    public List<Gruppe> getGruppen() {
        return gruppen;
    }

    // Days up to this daily mean count for the heat load; above it the house hardly needs heating
    static final double HEIZLAST_BIS = 12;
    static final int HEIZLAST_MIN_TAGE = 30;
    static final double HEIZLAST_MIN_SPANNE = 8;

    /**
     * Heat load of the house from the stored days: a straight line through the daily heat (kW = kWh/24) over the
     * daily mean outdoor temperature of the heating days
     *
     * @param tage    days with heat and outdoor temperature
     * @param aussen  outdoor temperature to evaluate, e.g. the design temperature
     * @return heat load in kW, null with fewer than 30 heating days or less than 8 K between the coldest and the
     * warmest of them
     */
    static Double heizlast(List<Tag> tage, double aussen) {
        List<Tag> h = tage.stream().filter(t -> t.aussentemp() < HEIZLAST_BIS && t.waermeKWh() > 0).toList();
        if (h.size() < HEIZLAST_MIN_TAGE) {
            return null;
        }
        double min = h.stream().mapToDouble(Tag::aussentemp).min().orElse(0);
        double max = h.stream().mapToDouble(Tag::aussentemp).max().orElse(0);
        if (max - min < HEIZLAST_MIN_SPANNE) {
            return null;
        }
        double mx = h.stream().mapToDouble(Tag::aussentemp).average().orElse(0);
        double my = h.stream().mapToDouble(t -> t.waermeKWh() / 24).average().orElse(0);
        double sxy = 0;
        double sxx = 0;
        for (Tag t : h) {
            sxy += (t.aussentemp() - mx) * (t.waermeKWh() / 24 - my);
            sxx += (t.aussentemp() - mx) * (t.aussentemp() - mx);
        }
        double b = sxy / sxx;
        return my + b * (aussen - mx);
    }

    /**
     * Sentence on the heat load at the design temperature from the own data, null while there are too few days
     */
    public String heizlastSatz(double auslegung) {
        List<Tag> t = tage;
        Double kw = heizlast(t, auslegung);
        if (kw == null) {
            return null;
        }
        long heiztage = t.stream().filter(x -> x.aussentemp() < HEIZLAST_BIS && x.waermeKWh() > 0).count();
        LocalDate ab = t.stream().map(Tag::datum).min(LocalDate::compareTo).orElse(null);
        return "Aus den eigenen Daten (" + heiztage + " Heiztage" + (ab == null ? "" : " seit "
                + ab.format(java.time.format.DateTimeFormatter.ofPattern("MM/yyyy"))) + ") braucht das Haus bei "
                + String.format(java.util.Locale.GERMANY, "%.0f", auslegung) + " °C etwa "
                + String.format(java.util.Locale.GERMANY, "%.1f", kw) + " kW.";
    }

    /**
     * Complete days of the last calculation
     */
    public List<Tag> getTage() {
        return tage;
    }

    /**
     * Bucket of the outdoor temperature if it is not the bucket of the service, otherwise null
     */
    public String getTemperaturBucket() {
        return temperaturEntity.isEmpty() || temperaturBucket.isEmpty() ? null : temperaturBucket;
    }

    /**
     * Daily mean of the outdoor temperature from the configured source
     */
    public Map<LocalDate, Double> aussentemperatur(Instant von, Instant bis) {
        String bucket = influx.getBucket();
        return temperaturEntity.isEmpty()
                ? tageswerte(von, bis, bucket, "WP_Aussentemp", null, "mean()", "")
                : tageswerte(von, bis, temperaturBucket.isEmpty() ? bucket : temperaturBucket, "°C",
                temperaturEntity, "mean()", "");
    }

    /**
     * Daily mean of a value of the heat pump, e.g. WP_Heizungsdruck
     */
    Map<LocalDate, Double> tagesmittel(String measurement, Instant von, Instant bis) {
        return tageswerte(von, bis, influx.getBucket(), measurement, null, "mean()", "");
    }

    /**
     * Means of a value of the heat pump in windows of e.g. "10m" or "1h", by the end of the window
     */
    Map<Instant, Double> mittelwerte(String measurement, String fenster, Instant von, Instant bis) {
        return fensterwerte(von, bis, influx.getBucket(), measurement, null, fenster);
    }

    /**
     * Means of the outdoor temperature from the configured source in windows of e.g. "10m"
     */
    Map<Instant, Double> aussentemperaturMittel(String fenster, Instant von, Instant bis) {
        String bucket = influx.getBucket();
        return temperaturEntity.isEmpty() ? fensterwerte(von, bis, bucket, "WP_Aussentemp", null, fenster)
                : fensterwerte(von, bis, temperaturBucket.isEmpty() ? bucket : temperaturBucket, "°C",
                temperaturEntity, fenster);
    }

    private Map<Instant, Double> fensterwerte(Instant von, Instant bis, String bucket, String measurement,
                                              String entity, String fenster) {
        Map<Instant, Double> werte = new TreeMap<>();
        // In parts of 30 days, 10 minute means of a whole winter take longer than the InfluxDB client waits
        for (Instant teil = von; teil.isBefore(bis); teil = teil.plus(Duration.ofDays(30))) {
            Instant teilBis = teil.plus(Duration.ofDays(30));
            werte.putAll(influx.werte(fluxFenster(teil, teilBis.isAfter(bis) ? bis : teilBis, bucket, measurement,
                    entity, fenster)));
        }
        return werte;
    }

    static String fluxFenster(Instant von, Instant bis, String bucket, String measurement, String entity,
                              String fenster) {
        if (!fenster.matches("[0-9]{1,3}[mh]")) {
            throw new IllegalArgumentException("Ungültiges Fenster: " + fenster);
        }
        pruefeNamen(bucket, measurement, entity);
        return "from(bucket: \"" + bucket + "\") |> range(start: " + von + ", stop: " + bis + ")"
                + " |> filter(fn: (r) => r._measurement == \"" + measurement + "\" and r._field == \"value\""
                + (entity == null ? "" : " and r.entity_id == \"" + entity + "\"") + ")"
                + " |> aggregateWindow(every: " + fenster + ", fn: mean, createEmpty: false)"
                + " |> keep(columns: [\"_time\", \"_value\"])";
    }

    public LocalDate getStart() {
        return start;
    }

    public Instant getBerechnet() {
        return berechnet;
    }

    /**
     * Complete days from von to bis (excluded) with starts, run time, heat, estimated electricity, outdoor
     * temperature and setting; also used by the comparison of the heating seasons
     */
    List<Tag> tage(Instant von, Instant bis) {
        String bucket = influx.getBucket();
        Map<LocalDate, Double> werte = tageswerte(von, bis, bucket, "WP_LeistungInverter", null, "count()", "");
        // A start is counted when a standstill gets longer than the break of a defrost. Counting every change from
        // standstill to running gave 23 to 30 "starts" on cold days, two thirds of them restarts after a defrost
        // (winter 2025/26: 1116 of 1724), which says nothing about the setting.
        Map<LocalDate, Double> starts = tageswerte(von, bis, bucket, "WP_LeistungInverter", null, "count()",
                " |> map(fn: (r) => ({r with _value: if r._value > " + LAEUFT_AB_W + " then 1 else 0}))"
                        + " |> stateDuration(fn: (r) => r._value == 0, column: \"aus\", unit: 1s)"
                        + " |> map(fn: (r) => ({r with _value: if r.aus >= "
                        + Fehlstarts.MIN_STILLSTAND_START.toSeconds() + " then 1 else 0}))"
                        + " |> difference() |> filter(fn: (r) => r._value == 1)");
        // Every change from standstill to running; those that are no start follow the short break of a defrost.
        // WP_Abtauung is stored only since 2026-09-25, this way the defrosts of the older days are counted too.
        Map<LocalDate, Double> anlaeufe = tageswerte(von, bis, bucket, "WP_LeistungInverter", null, "count()",
                " |> map(fn: (r) => ({r with _value: if r._value > " + LAEUFT_AB_W + " then 1 else 0}))"
                        + " |> difference() |> filter(fn: (r) => r._value == 1)");
        Map<LocalDate, Double> laufzeit = tageswerte(von, bis, bucket, "WP_LeistungInverter", null,
                "integral(unit: 1h)",
                " |> map(fn: (r) => ({r with _value: if r._value > " + LAEUFT_AB_W + " then 1.0 else 0.0}))");
        Map<LocalDate, Double> waerme = tageswerte(von, bis, bucket, "WP_AbgabeWaerme", null, "spread()", "");
        Map<LocalDate, Double> temperatur = aussentemperatur(von, bis);
        // Up to today: the setting is stored only since 2026-09-22, for days before the first stored value applies
        Instant heute = LocalDate.now(ZONE).plusDays(1).atStartOfDay(ZONE).toInstant();
        Map<LocalDate, Double> einstellung = tageswerte(von, bis.isAfter(heute) ? bis : heute, bucket,
                "WP_Einstellung_Waermebedarf", null, "last()", "");
        // Estimated real power integrated over the day, in Wh
        // Computed for every stored value, so in smaller parts than the other values
        Map<LocalDate, Double> strom = tageswerte(von, bis, bucket, "WP_LeistungInverter", null, "integral(unit: 1h)",
                " |> " + Waermepumpe.wirkleistungFlux(LAEUFT_AB_W), TAGE_JE_ABFRAGE_STROM);
        return tage(werte, starts, anlaeufe, laufzeit, waerme, temperatur, einstellung, strom);
    }

    /**
     * Joins the daily values. Days with gaps or without temperature are skipped. The defrosts are the run-ups that
     * are no start. The setting is taken from the last
     * stored day before; before the first stored setting (2026-09-22) the first stored value is used.
     */
    static List<Tag> tage(Map<LocalDate, Double> werte, Map<LocalDate, Double> starts,
                          Map<LocalDate, Double> anlaeufe, Map<LocalDate, Double> laufzeit,
                          Map<LocalDate, Double> waerme,
                          Map<LocalDate, Double> temperatur, Map<LocalDate, Double> einstellung) {
        return tage(werte, starts, anlaeufe, laufzeit, waerme, temperatur, einstellung, Map.of());
    }

    /**
     * @param strom estimated real energy of the inverter per day in Wh
     */
    static List<Tag> tage(Map<LocalDate, Double> werte, Map<LocalDate, Double> starts,
                          Map<LocalDate, Double> anlaeufe, Map<LocalDate, Double> laufzeit,
                          Map<LocalDate, Double> waerme, Map<LocalDate, Double> temperatur,
                          Map<LocalDate, Double> einstellung, Map<LocalDate, Double> strom) {
        TreeMap<LocalDate, Double> einstellungen = new TreeMap<>(einstellung);
        List<Tag> tage = new ArrayList<>();
        if (einstellungen.isEmpty()) {
            return tage;
        }
        for (Map.Entry<LocalDate, Double> tag : new TreeMap<>(werte).entrySet()) {
            LocalDate datum = tag.getKey();
            Double aussentemp = temperatur.get(datum);
            if (tag.getValue() < MIN_WERTE_PRO_TAG || aussentemp == null || !waerme.containsKey(datum)) {
                continue;
            }
            Map.Entry<LocalDate, Double> gueltig = einstellungen.floorEntry(datum);
            double waermebedarf = gueltig != null ? gueltig.getValue() : einstellungen.firstEntry().getValue();
            int startsTag = starts.getOrDefault(datum, 0d).intValue();
            // A start is counted when its standstill gets longer than 3 minutes, a run-up when the compressor runs
            // again: around midnight the two can fall on different days, so the difference is not below 0
            int abtauungen = Math.max(0, anlaeufe.getOrDefault(datum, 0d).intValue() - startsTag);
            tage.add(new Tag(datum, aussentemp, startsTag, laufzeit.getOrDefault(datum, 0d),
                    waerme.get(datum) * 1000, waermebedarf, abtauungen, strom.getOrDefault(datum, 0d) / 1000));
        }
        return tage;
    }

    /**
     * Groups the days by temperature band and setting, the coldest band first
     */
    static List<Gruppe> vergleich(List<Tag> tage) {
        Map<String, List<Tag>> gruppiert = new LinkedHashMap<>();
        tage.stream()
                .filter(tag -> band(tag.aussentemp()) >= 0)
                .sorted(Comparator.comparingInt((Tag tag) -> band(tag.aussentemp()))
                        .thenComparing(Comparator.comparingDouble(Tag::waermebedarf).reversed()))
                .forEach(tag -> gruppiert.computeIfAbsent(band(tag.aussentemp()) + "|" + tag.waermebedarf(),
                        k -> new ArrayList<>()).add(tag));
        List<Gruppe> gruppen = new ArrayList<>();
        for (List<Tag> gruppe : gruppiert.values()) {
            int n = gruppe.size();
            double starts = gruppe.stream().mapToInt(Tag::starts).sum();
            double laufzeit = gruppe.stream().mapToDouble(Tag::laufzeitH).sum();
            double waerme = gruppe.stream().mapToDouble(Tag::waermeKWh).sum();
            Tag erster = gruppe.get(0);
            gruppen.add(new Gruppe(bandName(band(erster.aussentemp())), erster.waermebedarf(), n,
                    gruppe.stream().mapToDouble(Tag::aussentemp).average().orElse(0), starts / n, laufzeit / n,
                    starts > 0 ? laufzeit / starts : 0, waerme / n, laufzeit > 0 ? waerme / laufzeit : 0,
                    gruppe.stream().map(Tag::datum).max(Comparator.naturalOrder()).orElse(null),
                    gruppe.stream().mapToInt(Tag::abtauungen).sum() / (double) n));
        }
        return gruppen;
    }

    /**
     * One row per temperature band: the setting used last and, if the band also has days with another setting, the
     * one used before it
     */
    public record Vergleich(String band, Gruppe vorher, Gruppe nachher) {
    }

    /**
     * Groups by band for the table, the coldest band first
     */
    static List<Vergleich> vorherNachher(List<Gruppe> gruppen) {
        Map<String, List<Gruppe>> jeBand = new LinkedHashMap<>();
        gruppen.forEach(g -> jeBand.computeIfAbsent(g.band(), k -> new ArrayList<>()).add(g));
        List<Vergleich> zeilen = new ArrayList<>();
        for (Map.Entry<String, List<Gruppe>> band : jeBand.entrySet()) {
            List<Gruppe> zeitlich = band.getValue().stream().sorted(Comparator.comparing(Gruppe::bis)).toList();
            Gruppe nachher = zeitlich.get(zeitlich.size() - 1);
            Gruppe vorher = zeitlich.size() > 1 ? zeitlich.get(zeitlich.size() - 2) : null;
            zeilen.add(new Vergleich(band.getKey(), vorher, nachher));
        }
        return zeilen;
    }

    /**
     * Rating of the current setting against the one before in one temperature band: by the starts, "zu knapp?" only
     * when the compressor runs nearly all day, a change of the heat per day of more than 10 % is added
     */
    static String bewertung(Gruppe vorher, Gruppe nachher) {
        if (nachher.tage() >= MIN_TAGE && nachher.laufzeitProTag() > MAX_LAUFZEIT_H) {
            return "zu knapp?";
        }
        if (vorher == null) {
            return "–";
        }
        if (vorher.tage() < MIN_TAGE || nachher.tage() < MIN_TAGE) {
            return "zu wenige Tage";
        }
        String starts = nachher.startsProTag() <= vorher.startsProTag() * STARTS_BESSER ? "besser"
                : nachher.startsProTag() >= vorher.startsProTag() / STARTS_BESSER ? "schlechter" : "kaum Unterschied";
        if (nachher.waermeProTag() < vorher.waermeProTag() * (1 - WAERME_TOLERANZ)) {
            return starts + ", weniger Wärme";
        }
        if (nachher.waermeProTag() > vorher.waermeProTag() * (1 + WAERME_TOLERANZ)) {
            return starts + ", mehr Wärme";
        }
        return starts;
    }

    public List<Vergleich> getVergleich() {
        return vorherNachher(gruppen);
    }

    /**
     * Index of the band of the daily mean temperature, -1 above the last band
     */
    static int band(double aussentemp) {
        for (int i = 0; i < BAENDER.length; i++) {
            if (aussentemp < BAENDER[i]) {
                return i;
            }
        }
        return -1;
    }

    static String bandName(int band) {
        if (band == 0) {
            return "unter " + (int) BAENDER[0] + " °C";
        }
        return (int) BAENDER[band - 1] + " bis " + (int) BAENDER[band] + " °C";
    }

    /**
     * One value per local day from the measurement, e.g. count() or mean(). The filter is put in front of the
     * aggregation.
     */
    private Map<LocalDate, Double> tageswerte(Instant von, Instant bis, String bucket, String measurement,
                                              String entity, String funktion, String filter) {
        return tageswerte(von, bis, bucket, measurement, entity, funktion, filter, TAGE_JE_ABFRAGE);
    }

    private Map<LocalDate, Double> tageswerte(Instant von, Instant bis, String bucket, String measurement,
                                              String entity, String funktion, String filter, int tageJeAbfrage) {
        Map<LocalDate, Double> tage = new TreeMap<>();
        // In parts, a query over years takes longer than the InfluxDB client waits
        for (LocalDate tag = von.atZone(ZONE).toLocalDate(); tag.atStartOfDay(ZONE).toInstant().isBefore(bis);
             tag = tag.plusDays(tageJeAbfrage)) {
            Instant teilBis = tag.plusDays(tageJeAbfrage).atStartOfDay(ZONE).toInstant();
            influx.werte(flux(tag.atStartOfDay(ZONE).toInstant(), teilBis.isAfter(bis) ? bis : teilBis, bucket,
                            measurement, entity, funktion, filter))
                    .forEach((zeit, wert) -> tage.put(zeit.atZone(ZONE).toLocalDate(), wert));
        }
        return tage;
    }

    private static void pruefeNamen(String bucket, String measurement, String entity) {
        if (!InfluxController.bucketName(bucket)) {
            throw new IllegalArgumentException("Ungültiger Name: " + bucket);
        }
        for (String name : new String[]{measurement, entity == null ? "x" : entity}) {
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Ungültiger Name: " + name);
            }
        }
    }

    static String flux(Instant von, Instant bis, String bucket, String measurement, String entity,
                       String funktion, String filter) {
        pruefeNamen(bucket, measurement, entity);
        return "import \"timezone\"\n"
                + "option location = timezone.location(name: \"" + ZONE.getId() + "\")\n"
                + "from(bucket: \"" + bucket + "\") |> range(start: " + von + ", stop: " + bis + ")"
                + " |> filter(fn: (r) => r._measurement == \"" + measurement + "\" and r._field == \"value\""
                + (entity == null ? "" : " and r.entity_id == \"" + entity + "\"") + ")"
                + filter
                + " |> aggregateWindow(every: 1d, fn: (tables=<-, column) => tables |> " + funktion
                + ", createEmpty: false, timeSrc: \"_start\")"
                + " |> keep(columns: [\"_time\", \"_value\"])";
    }
}
