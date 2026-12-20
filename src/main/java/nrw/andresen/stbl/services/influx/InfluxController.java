package nrw.andresen.stbl.services.influx;

import com.influxdb.LogLevel;
import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.InfluxDBClientFactory;
import com.influxdb.client.InfluxDBClientOptions;
import com.influxdb.client.WriteApi;
import com.influxdb.client.WriteOptions;
import com.influxdb.client.domain.WritePrecision;
import com.influxdb.client.write.events.WriteErrorEvent;
import com.influxdb.client.write.events.WriteSuccessEvent;
import com.influxdb.client.write.Point;
import com.influxdb.query.FluxRecord;
import com.influxdb.query.FluxTable;
import jakarta.annotation.PreDestroy;
import nrw.andresen.stbl.services.can.Fehlerliste;
import nrw.andresen.stbl.services.can.ValueContainer;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@Component
public class InfluxController {

    // The clock of the WPM runs in local time
    private static final ZoneId WPM_ZONE = ZoneId.of("Europe/Berlin");

    // Only plain names are put into the Flux query, everything else is rejected
    private static final Pattern SERIES_NAME = Pattern.compile("[A-Za-z0-9_]{1,64}");
    // Name of a bucket, the same in the settings and in every query: InfluxDB allows more, these characters are
    // safe inside the quoted name of a Flux query
    private static final Pattern BUCKET_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /**
     * True if the name can be used as a bucket in a query
     */
    public static boolean bucketName(String name) {
        return name != null && BUCKET_NAME.matcher(name).matches();
    }


    static final String AUSGESCHALTET = "InfluxDB ist ausgeschaltet (influx.enabled=false)";

    private final boolean aktiv;
    private InfluxDBClient client;
    private String bucket;
    private String org;
    private WriteApi writeApi;
    // Writing is asynchronous, the result of the last batch is kept for the check of the service
    private volatile Instant letzterSchreiberfolg;
    private volatile Instant letzterSchreibfehler;
    private volatile String schreibfehler;

    /**
     * Time series of one stored value, times in epoch milliseconds
     */
    public record History(String name, long[] time, double[] value) {
    }

    /**
     * @param aktiv false runs the service without InfluxDB: nothing is stored, the evaluations and the courses of
     *              the values are missing, the other settings are not needed
     */
    public InfluxController(@Value("${influx.enabled:true}") boolean aktiv,
                            @Value("${influx.url:}") String influxURL, @Value("${influx.token:}") String token,
                            @Value("${influx.org:}") String org, @Value("${influx.bucket:}") String bucket){
        this.aktiv = aktiv;
        this.bucket = bucket;
        this.org = org;
        if (!aktiv) {
            return;
        }
        // Daily values over several months take longer than the default of 10 s
        OkHttpClient.Builder http = new OkHttpClient.Builder().readTimeout(Duration.ofSeconds(60));
        client = InfluxDBClientFactory.create(InfluxDBClientOptions.builder().url(influxURL)
                        .authenticateToken(token.toCharArray()).org(org).bucket(bucket).okHttpClient(http).build())
                .setLogLevel(LogLevel.NONE);
        writeApi = client.getWriteApi(WriteOptions.builder().flushInterval(5_000).build());
        writeApi.listenEvents(WriteSuccessEvent.class, event -> letzterSchreiberfolg = Instant.now());
        writeApi.listenEvents(WriteErrorEvent.class, event -> {
            letzterSchreibfehler = Instant.now();
            schreibfehler = event.getThrowable().getMessage();
        });

    }

    /**
     * Sends the values not yet written and ends the threads of the client, e.g. before a restart of the service
     */
    @PreDestroy
    public void schliessen() {
        if (client != null) {
            client.close();
        }
    }

    /**
     * False if the service runs without InfluxDB (influx.enabled=false)
     */
    public boolean isAktiv() {
        return aktiv;
    }

    private InfluxDBClient client() {
        if (!aktiv) {
            throw new IllegalStateException(AUSGESCHALTET);
        }
        return client;
    }

    public void storePoints(List<Point> points){
        if (!aktiv || points.isEmpty()) {
            return;
        }
        writeApi.writePoints(bucket, org, points);

    }

    /**
     * Creates a point with the time the value was received, so outdated values are not stored as current ones
     */
    public Point createPoint(String name, ValueContainer<Double> value){
        return Point.measurement("WP_"+ name)
                .time(value.getTimestamp(), WritePrecision.NS)
                .addField("value", value.getValue());

    }

    /**
     * Point of an entry of the fault list at the time of the entry. The WPM keeps only the last 20 entries, stored
     * they stay available. The same entry stored again replaces the point, so the whole list can be stored each time.
     */
    public static Point createFehlerPoint(Fehlerliste.Eintrag eintrag) {
        return Point.measurement("WP_Fehler")
                .time(eintrag.zeit().atZone(WPM_ZONE).toInstant(), WritePrecision.S)
                .addTag("code", String.valueOf(eintrag.code()))
                .addField("code", eintrag.code())
                .addField("text", eintrag.text());
    }

    /**
     * Mean values of the stored value name (without the prefix WP_) over the given range, one per window.
     * The token needs read access to the bucket.
     */
    public History history(String name, Duration range, Duration window) {
        return history(name, range, window, "");
    }

    /**
     * Like history, with a step applied to every stored value before the means, e.g. a map
     */
    public History history(String name, Duration range, Duration window, String schritt) {
        return history(name, flux(bucket, name, range, window, schritt));
    }

    /**
     * Mean values of the stored value name between two times, e.g. one day, one per window
     */
    public History history(String name, Instant von, Instant bis, Duration window) {
        return history(name, flux(bucket, name, von, bis, window));
    }

    private History history(String name, String flux) {
        List<FluxRecord> records = new ArrayList<>();
        for (FluxTable table : client().getQueryApi().query(flux, org)) {
            records.addAll(table.getRecords());
        }
        records.sort(Comparator.comparing(FluxRecord::getTime));
        long[] time = new long[records.size()];
        double[] value = new double[records.size()];
        for (int i = 0; i < records.size(); i++) {
            Instant t = records.get(i).getTime();
            time[i] = t == null ? 0 : t.toEpochMilli();
            value[i] = ((Number) records.get(i).getValue()).doubleValue();
        }
        return new History(name, time, value);
    }

    /**
     * Values of a Flux query with one value per time, e.g. daily values, sorted by time. Missing values are skipped.
     */
    public Map<Instant, Double> werte(String flux) {
        Map<Instant, Double> werte = new LinkedHashMap<>();
        List<FluxRecord> records = new ArrayList<>();
        for (FluxTable table : client().getQueryApi().query(flux, org)) {
            records.addAll(table.getRecords());
        }
        records.sort(Comparator.comparing(FluxRecord::getTime));
        for (FluxRecord record : records) {
            if (record.getValue() instanceof Number wert && record.getTime() != null) {
                werte.put(record.getTime(), wert.doubleValue());
            }
        }
        return werte;
    }

    /**
     * Last value of one series with its display name, null if the series has none
     */
    public record Letzter(double wert, String name) {
    }

    /**
     * The value of each table of a Flux query by one of its columns, e.g. the last value per entity, with the text
     * of another column as name. Tables without a number or without the column are skipped.
     */
    public Map<String, Letzter> letzteJe(String flux, String spalte, String namensspalte) {
        Map<String, Letzter> werte = new LinkedHashMap<>();
        for (FluxTable table : client().getQueryApi().query(flux, org)) {
            for (FluxRecord record : table.getRecords()) {
                if (record.getValue() instanceof Number wert && record.getValueByKey(spalte) instanceof String s) {
                    werte.put(s, new Letzter(wert.doubleValue(),
                            record.getValueByKey(namensspalte) instanceof String name ? name : null));
                }
            }
        }
        return werte;
    }

    /**
     * True if InfluxDB answers
     */
    public boolean erreichbar() {
        return Boolean.TRUE.equals(client().ping());
    }

    /**
     * Reads one value of the last day from the bucket, throws if the token has no read access
     */
    public void lesen(String bucket) {
        if (!bucketName(bucket)) {
            throw new IllegalArgumentException("Unbekannter Bucket: " + bucket);
        }
        client().getQueryApi().query("from(bucket: \"" + bucket + "\") |> range(start: -1d) |> limit(n: 1)", org);
    }

    /**
     * Last stored value of WP_name within the last 30 days, null if there is none
     */
    public Double letzterWert(String name) {
        if (!SERIES_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Unbekannter Wert: " + name);
        }
        Map<Instant, Double> werte = werte("from(bucket: \"" + bucket + "\") |> range(start: -30d)"
                + " |> filter(fn: (r) => r._measurement == \"WP_" + name + "\" and r._field == \"value\")"
                + " |> last() |> keep(columns: [\"_time\", \"_value\"])");
        return werte.isEmpty() ? null : werte.values().iterator().next();
    }

    /**
     * Time of the first or last stored value of WP_name between von and bis that is above 0 (laeuft) or not, null if
     * there is none
     */
    public Instant zeitpunkt(String name, boolean ueberNull, Instant von, Instant bis, boolean erster) {
        if (!SERIES_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Unbekannter Wert: " + name);
        }
        Map<Instant, Double> werte = werte("from(bucket: \"" + bucket + "\") |> range(start: " + von + ", stop: "
                + bis + ") |> filter(fn: (r) => r._measurement == \"WP_" + name + "\" and r._field == \"value\")"
                + " |> filter(fn: (r) => r._value " + (ueberNull ? ">" : "<=") + " 0.0) |> "
                + (erster ? "first()" : "last()") + " |> keep(columns: [\"_time\", \"_value\"])");
        return werte.isEmpty() ? null : werte.keySet().iterator().next();
    }

    public Instant getLetzterSchreiberfolg() {
        return letzterSchreiberfolg;
    }

    public Instant getLetzterSchreibfehler() {
        return letzterSchreibfehler;
    }

    public String getSchreibfehler() {
        return schreibfehler;
    }

    public String getBucket() {
        return bucket;
    }

    static String flux(String bucket, String name, Duration range, Duration window) {
        return flux(bucket, name, range, window, "");
    }

    static String flux(String bucket, String name, Instant von, Instant bis, Duration window) {
        return flux(bucket, name, "start: " + von.truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + ", stop: "
                + bis.truncatedTo(java.time.temporal.ChronoUnit.SECONDS), window, "");
    }

    static String flux(String bucket, String name, Duration range, Duration window, String schritt) {
        return flux(bucket, name, "start: -" + range.toSeconds() + "s", window, schritt);
    }

    private static String flux(String bucket, String name, String spanne, Duration window, String schritt) {
        if (name == null || !SERIES_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Unbekannter Wert: " + name);
        }
        return "from(bucket: \"" + bucket + "\")"
                + " |> range(" + spanne + ")"
                + " |> filter(fn: (r) => r._measurement == \"WP_" + name + "\" and r._field == \"value\")"
                + (schritt.isEmpty() ? "" : " |> " + schritt)
                + " |> aggregateWindow(every: " + window.toSeconds() + "s, fn: mean, createEmpty: false)"
                + " |> keep(columns: [\"_time\", \"_value\"])";
    }


}
