package nrw.andresen.stbl.services;

import nrw.andresen.stbl.services.influx.InfluxController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How many valves of the heating circuits are open. The heat pump does not know them: the positions come from
 * Home Assistant entities in InfluxDB (with their display name, the tag friendly_name), e.g. the actuators of a KNX or another room control, set on the
 * configuration page (auswertung.ventile.entities). Read every minute in the background; without the setting
 * nothing is read and the drawing of the plant shows nothing.
 */
@Component
public class Ventile {

    static final String BUCKET = "auswertung.ventile.bucket";
    static final String ENTITIES = "auswertung.ventile.entities";
    static final int HOECHSTENS = 40;
    // Home Assistant only stores a value when it changes, a closed valve can be silent for weeks
    static final Duration SUCHEN = Duration.ofDays(90);
    // The long search costs InfluxDB seconds: done at the start, after a changed setting and then every few hours,
    // in between only the values of the last minutes are read and added
    static final Duration GANZ_NEU = Duration.ofHours(6);
    static final Duration KURZ = Duration.ofMinutes(10);
    // The page shows no count older than this
    static final Duration AKTUELL = Duration.ofMinutes(5);
    // One entity, with * at the beginning or the end for any characters
    private static final Pattern EINTRAG = Pattern.compile("\\*?[A-Za-z0-9_]{1,64}\\*?");

    /**
     * One valve: name of the room and position, percent or 0 and 1
     */
    public record Kreis(String name, double wert) {
    }

    /**
     * @param offen  valves with a position above 0
     * @param gesamt entities with a value
     * @param kreise the valves by name, at most HOECHSTENS
     */
    public record Stand(int offen, int gesamt, Instant gelesen, List<Kreis> kreise) {
    }

    private final Logger logger = LoggerFactory.getLogger(Ventile.class);
    @Autowired
    private InfluxController influx;
    @Autowired
    private Konfiguration konfiguration;
    private volatile Stand stand;
    // Last value per entity, the setting it belongs to and the time of the last long search; only used by lesen()
    private final Map<String, InfluxController.Letzter> letzte = new java.util.HashMap<>();
    private String gelesenFuer = "";
    private Instant ganzGelesen;

    /**
     * The entries of the setting: entities separated by commas, blanks around them do not count
     *
     * @throws IllegalArgumentException with the reason in German if an entry is not an entity
     */
    static List<String> eintraege(String wert) {
        List<String> eintraege = new ArrayList<>();
        for (String teil : wert == null ? new String[0] : wert.split(",")) {
            String e = teil.trim();
            if (e.isEmpty()) {
                continue;
            }
            if (!EINTRAG.matcher(e).matches()) {
                throw new IllegalArgumentException("Entities mit Komma getrennt, nur Buchstaben, Ziffern und "
                        + "Unterstrich, * am Anfang oder Ende für beliebige Zeichen");
            }
            if (!eintraege.contains(e)) {
                eintraege.add(e);
            }
        }
        if (eintraege.size() > HOECHSTENS) {
            throw new IllegalArgumentException("höchstens " + HOECHSTENS + " Einträge");
        }
        return eintraege;
    }

    /**
     * Flux query for the last value of every entity that fits an entry
     */
    static String flux(String bucket, List<String> eintraege, Duration spanne) {
        StringBuilder muster = new StringBuilder();
        for (String e : eintraege) {
            muster.append(muster.isEmpty() ? "" : "|").append(e.replace("*", ".*"));
        }
        return "from(bucket: \"" + bucket + "\") |> range(start: -" + spanne.toMinutes() + "m)"
                + " |> filter(fn: (r) => r._field == \"value\" and r.entity_id =~ /^(" + muster + ")$/)"
                // Several series of one entity, e.g. after it was renamed, come one after the other: by time first
                + " |> group(columns: [\"entity_id\"]) |> sort(columns: [\"_time\"]) |> last()";
    }

    static Stand zaehlen(Map<String, InfluxController.Letzter> letzte, Instant jetzt) {
        List<String> entities = new ArrayList<>(letzte.keySet());
        List<String> roh = new ArrayList<>();
        for (String entity : entities) {
            String name = letzte.get(entity).name();
            roh.add(name == null || name.isBlank() ? entity.replace('_', ' ') : name.trim());
        }
        List<String> namen = namen(roh);
        List<Kreis> kreise = new ArrayList<>();
        for (int n = 0; n < entities.size(); n++) {
            kreise.add(new Kreis(namen.get(n), letzte.get(entities.get(n)).wert()));
        }
        kreise.sort(java.util.Comparator.comparing(Kreis::name, String.CASE_INSENSITIVE_ORDER));
        return new Stand((int) kreise.stream().filter(k -> k.wert() > 0).count(), kreise.size(), jetzt,
                List.copyOf(kreise.subList(0, Math.min(kreise.size(), HOECHSTENS))));
    }

    /**
     * The names without the words all of them begin or end with: "Bad Stellgröße Heizung" and "Flur Stellgröße
     * Heizung" become "Bad" and "Flur". At least one word of every name stays.
     */
    static List<String> namen(List<String> roh) {
        if (roh.size() < 2) {
            return roh;
        }
        List<String[]> worte = roh.stream().map(n -> n.split("\\s+")).toList();
        int kuerzeste = worte.stream().mapToInt(w -> w.length).min().orElse(1);
        int vorn = 0;
        while (vorn < kuerzeste - 1 && gleich(worte, vorn, true)) {
            vorn++;
        }
        int hinten = 0;
        while (vorn + hinten < kuerzeste - 1 && gleich(worte, hinten, false)) {
            hinten++;
        }
        List<String> namen = new ArrayList<>();
        for (String[] w : worte) {
            namen.add(String.join(" ", java.util.Arrays.copyOfRange(w, vorn, w.length - hinten)));
        }
        return namen;
    }

    private static boolean gleich(List<String[]> worte, int stelle, boolean vonVorn) {
        String erstes = null;
        for (String[] w : worte) {
            String wort = w[vonVorn ? stelle : w.length - 1 - stelle];
            if (erstes == null) {
                erstes = wort;
            } else if (!erstes.equalsIgnoreCase(wort)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Half a minute after the start and then every minute; the setting is read from the file each time, so a
     * change on the configuration page applies without a restart
     */
    @Scheduled(initialDelay = 30000, fixedRate = 60000)
    public synchronized void lesen() {
        if (!influx.isAktiv()) {
            return;
        }
        String bucket = "";
        String entities = "";
        for (Konfiguration.Wert w : konfiguration.stand().werte()) {
            if (w.feld().name().equals(BUCKET)) {
                bucket = w.datei() == null ? "" : w.datei().trim();
            } else if (w.feld().name().equals(ENTITIES)) {
                entities = w.datei() == null ? "" : w.datei().trim();
            }
        }
        if (bucket.isEmpty()) {
            bucket = influx.getBucket();
        }
        try {
            List<String> eintraege = eintraege(entities);
            if (eintraege.isEmpty() || !InfluxController.bucketName(bucket)) {
                stand = null;
                gelesenFuer = "";
                return;
            }
            Instant jetzt = Instant.now();
            String fuer = bucket + " " + eintraege;
            boolean ganz = !fuer.equals(gelesenFuer) || ganzGelesen == null
                    || Duration.between(ganzGelesen, jetzt).compareTo(GANZ_NEU) > 0;
            Map<String, InfluxController.Letzter> neu = influx.letzteJe(flux(bucket, eintraege, ganz ? SUCHEN : KURZ),
                    "entity_id", "friendly_name");
            if (ganz) {
                letzte.clear();
                gelesenFuer = fuer;
                ganzGelesen = jetzt;
            }
            letzte.putAll(neu);
            stand = letzte.isEmpty() ? null : zaehlen(letzte, jetzt);
        } catch (Exception e) {
            // The count stays until it is too old to be shown
            logger.debug("Valves of the heating circuits could not be read: " + e.getMessage());
        }
    }

    /**
     * The count of the last minutes, null without the setting, without values or without an answer of InfluxDB
     */
    public Stand stand() {
        Stand s = stand;
        return s == null || Duration.between(s.gelesen(), Instant.now()).compareTo(AKTUELL) > 0 ? null : s;
    }
}
