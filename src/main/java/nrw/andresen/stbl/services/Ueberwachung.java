package nrw.andresen.stbl.services;

import nrw.andresen.stbl.services.can.CanStatistik;
import nrw.andresen.stbl.services.can.Fehlerliste;
import nrw.andresen.stbl.services.can.ValueContainer;
import nrw.andresen.stbl.services.influx.InfluxController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Checks the heat pump and the service every minute and sends a mail when a warning becomes active, including
 * whether InfluxDB, the USBtin and the mail work.
 */
@Component
public class Ueberwachung {

    // The pressure has to come back this much within the limit before a new warning is possible
    private static final double DRUCK_HYSTERESE_BAR = 0.1;
    // A USBtin without answer for this time counts as failed
    private static final Duration MAX_OHNE_ANTWORT = Duration.ofSeconds(60);
    // The mean pressure of the last 24 hours is compared with the 24 hours before
    private static final Duration DRUCK_FENSTER = Duration.ofHours(24);
    // The warning for a falling pressure ends when the drop is this much smaller
    private static final double ABFALL_HYSTERESE_BAR = 0.05;
    // A mean needs values for this share of its time span, e.g. not right after a start of the service
    private static final double MIN_ABDECKUNG = 0.8;
    // Too little refrigerant: the superheat stays this far above its setpoint although the EXV is this far open.
    // With a hot gas of 101 °C at 100 Hz on 2026-11-23 the superheat was on its setpoint and the EXV 37 % open.
    static final double UEBERHITZUNG_UEBER_SOLL_K = 5;
    static final double EXV_WEIT_OFFEN_PROZENT = 80;
    // Values for the text of a warning must be this fresh
    private static final Duration MAX_ALTER_TEXT = Duration.ofMinutes(5);

    private final Logger logger = LoggerFactory.getLogger(Ueberwachung.class);
    @Autowired
    private Waermepumpe wp;
    @Autowired
    private CanBus can;
    @Autowired
    private EmailService mail;
    @Autowired
    private PushoverService pushover;
    // Lazy: the MQTT service reads the warnings of this class itself
    @Autowired
    @org.springframework.context.annotation.Lazy
    private MqttService mqtt;
    @Autowired
    private InfluxController influx;
    @Autowired
    private WaermebedarfVergleich vergleich;
    @Autowired
    private Geraete geraete;
    @Autowired(required = false)
    private Konfiguration konfiguration;
    // The values from Home Assistant the evaluations read, checked for new readings
    @Value("${auswertung.haushalt.bucket:}")
    private String haushaltBucket = "";
    @Value("${auswertung.haushalt.zaehler:}")
    private String hauszaehler = "";
    @Value("${auswertung.aussentemp.bucket:}")
    private String aussenBucket = "";
    @Value("${auswertung.aussentemp.entity:}")
    private String aussenEntity = "";
    @Value("${auswertung.pv.ertrag:}")
    private String pvErtrag = "";

    private volatile double druckMin;
    private volatile double druckMax;
    private volatile double antwortquoteMin;
    private volatile int startsProStundeMax;
    private volatile double hochdruckMax;
    private volatile double spreizungMax;
    private volatile double frostAussentemp;
    private volatile Duration frostOhneLauf;
    private volatile double druckAbfallMax;
    private volatile double niederdruckMin;
    private volatile double heissgasMax;
    private volatile double spannungMin;
    private volatile double spannungMax;
    private volatile double frostStunden;
    private volatile int abtauungMinuten;
    // Values this installation reached so far, from Erfahrungswerte, by key; empty until they are calculated
    private volatile Map<String, String> erfahrung = Map.of();
    private final Warnung druck;
    private final Warnung druckHoch;
    private final Warnung hochdruck;
    private final Warnung spreizung;
    private final Warnung keinHeizbetrieb;
    private final Warnung druckAbfall;
    private final Warnung niederdruck;
    private final Warnung heissgas;
    private final Warnung abtauung;
    private final Warnung spannung;
    private final Warnung heizstab;
    private final Warnung antwortquote;
    private final Warnung starts;
    private final Warnung dienst;
    // Compressor starts counter of the last hour
    private final Deque<ValueContainer<Double>> startsVerlauf = new ArrayDeque<>();
    // Outdoor temperature and heating pressure once a minute, for the means over hours
    private final Deque<Messung> aussentempVerlauf = new ArrayDeque<>();
    private final Deque<Messung> druckVerlauf = new ArrayDeque<>();
    // Last minute with the compressor running, at first the first check after the start of the service
    private Instant letzterLauf;
    // Checks over the network (InfluxDB reachable and readable) of the last run
    private volatile List<Pruefung> netz = List.of();
    // Last known value of each setting and the last changes as text, the newest first
    private final Map<String, Double> einstellungen = new HashMap<>();
    private final Deque<String> einstellungsaenderungen = new ArrayDeque<>();
    private volatile Instant geprueft;

    /**
     * Result of one check of the service
     */
    public record Pruefung(String name, boolean ok, String text, String erklaerung) {
    }

    /**
     * A value at a time, for the means over the last hours
     */
    record Messung(Instant zeit, double wert) {
    }

    public Ueberwachung(@Value("${warnung.heizungsdruck.min:1.3}") double druckMin,
                        @Value("${warnung.heizungsdruck.max:2.5}") double druckMax,
                        @Value("${warnung.antwortquote.min:90}") double antwortquoteMin,
                        @Value("${warnung.starts.proStunde:3}") int startsProStundeMax,
                        @Value("${warnung.hochdruck.max:38}") double hochdruckMax,
                        @Value("${warnung.spreizung.max:10}") double spreizungMax,
                        @Value("${warnung.frost.aussentemp:2}") double frostAussentemp,
                        @Value("${warnung.frost.stunden:4}") double frostStunden,
                        @Value("${warnung.heizungsdruck.abfall:0.15}") double druckAbfallMax,
                        @Value("${warnung.niederdruck.min:2.5}") double niederdruckMin,
                        @Value("${warnung.heissgas.max:105}") double heissgasMax,
                        @Value("${warnung.abtauung.minuten:15}") int abtauungMinuten,
                        @Value("${warnung.spannung.min:195}") double spannungMin,
                        @Value("${warnung.spannung.max:255}") double spannungMax) {
        this.druckMin = druckMin;
        this.druckMax = druckMax;
        this.antwortquoteMin = antwortquoteMin;
        this.startsProStundeMax = startsProStundeMax;
        this.hochdruckMax = hochdruckMax;
        this.spreizungMax = spreizungMax;
        this.frostAussentemp = frostAussentemp;
        this.frostOhneLauf = Duration.ofMinutes(Math.round(frostStunden * 60));
        this.druckAbfallMax = druckAbfallMax;
        this.niederdruckMin = niederdruckMin;
        this.heissgasMax = heissgasMax;
        this.spannungMin = spannungMin;
        this.spannungMax = spannungMax;
        hochdruck = new Warnung("Hochdruck hoch", "", Duration.ZERO);
        spreizung = new Warnung("Spreizung groß", "", Duration.ZERO);
        druck = new Warnung("Heizungsdruck niedrig", "", Duration.ZERO);
        druckHoch = new Warnung("Heizungsdruck hoch", "", Duration.ZERO);
        keinHeizbetrieb = new Warnung("Keine Wärme bei Frost", "", Duration.ZERO);
        druckAbfall = new Warnung("Heizungsdruck fällt", "", Duration.ZERO);
        niederdruck = new Warnung("Niederdruck niedrig", "", Duration.ZERO);
        heissgas = new Warnung("Heißgas heiß", "", Duration.ZERO);
        abtauung = new Warnung("Abtauung dauert lange", "", Duration.ZERO);
        spannung = new Warnung("Netzspannung", "", Duration.ZERO);
        heizstab = new Warnung("Heizstab läuft", "Stufe 1 oder 2 des Heizstabs (DHC) ist an. Der Heizstab braucht "
                + "für dieselbe Wärme ein Vielfaches an Strom; er darf erst unter der Bivalenztemperatur zuheizen.",
                Duration.ZERO);
        antwortquote = new Warnung("Antwortquote niedrig", "", Duration.ZERO);
        starts = new Warnung("Viele Verdichterstarts", "", Duration.ZERO);
        dienst = new Warnung("Dienstprüfung fehlgeschlagen", "Eine Prüfung des Dienstes schlägt fehl, z. B. "
                + "InfluxDB nicht erreichbar, Schreiben/Lesen nicht erlaubt oder ein Zähler aus Home Assistant "
                + "liefert keine Werte mehr.", Duration.ofMinutes(5));
        this.frostStunden = frostStunden;
        this.abtauungMinuten = abtauungMinuten;
        regelnSetzen();
        handlungenSetzen();
    }

    /**
     * Takes over the values this installation reached so far and adds them to the explanations of the warnings
     */
    public synchronized void erfahrungSetzen(Map<String, String> saetze) {
        erfahrung = saetze == null ? Map.of() : saetze;
        regelnSetzen();
    }

    /**
     * " " plus the sentence of this installation for the key, empty without it
     */
    private String erfahrung(String key) {
        String s = erfahrung.get(key);
        return s == null ? "" : " " + s;
    }

    /**
     * What to do for each warning, the third part of the mail
     */
    private void handlungenSetzen() {
        hochdruck.handlung("Endet die Warnung nach wenigen Minuten: nur beobachten. Bleibt sie oder kommt sie "
                + "wieder: prüfen, ob Heizkreise geschlossen sind, und den Schmutzfilter ansehen. Schaltet die "
                + "Wärmepumpe mit einer Störung ab, den Kundendienst rufen.");
        spreizung.handlung("Prüfen, ob Heizkreise geschlossen sind (Stellantriebe, Raumregler), und Schmutzfilter "
                + "und Umwälzpumpe ansehen. Kommt die Warnung an mehreren Tagen, den Installateur fragen.");
        druck.handlung("Heizungswasser nachfüllen. Kommt die Warnung bald nach dem Nachfüllen wieder, das Leck "
                + "suchen lassen.");
        druckHoch.handlung("Unter 3 bar besteht keine Eile. Schwankt der Druck beim Heizen stark, das "
                + "Ausdehnungsgefäß (Vordruck) vom Installateur prüfen lassen.");
        keinHeizbetrieb.handlung("Gleich am Gerät nachsehen: Anzeige des Wärmepumpenmanagers, Sicherungen, "
                + "EVU-Sperre. Bei einer Störung den Kundendienst rufen, das Haus kühlt sonst aus.");
        druckAbfall.handlung("Heute nachsehen, ob Wasser austritt: Heizkreisverteiler, Sicherheitsventil, "
                + "Wärmepumpe. Ohne sichtbares Wasser den Druck weiter beobachten, auf der Seite Zustand steht der "
                + "Druckverlust im Winter bei 30 °C.");
        niederdruck.handlung("Den Verdampfer ansehen. Ist er stark vereist, die nächste Abtauung abwarten. "
                + "Wiederholt sich die Warnung ohne Eis, den Kundendienst den Kältekreis prüfen lassen.");
        heissgas.handlung("Eine einzelne Meldung bei Frost oder hoher Last: nichts tun, die Wärmepumpe begrenzt die "
                + "Temperatur selbst. Häuft sie sich bei mildem Wetter, den Kundendienst das Kältemittel prüfen "
                + "lassen.");
        abtauung.handlung("Am Außengerät nachsehen, ob Eis am Verdampfer bleibt und das Tauwasser abläuft. Bleibt "
                + "nach der Abtauung Eis stehen, den Kundendienst rufen.");
        spannung.handlung("Meist liegt es am Stromnetz und endet von selbst: beobachten. Hält es an oder kommt es "
                + "täglich, den Netzbetreiber fragen.");
        heizstab.handlung("Prüfen, ob es so kalt ist, dass der Heizstab zuheizen darf, oder ob die Wärmepumpe mit "
                + "einer Störung steht. Läuft er bei mildem Wetter, Störung und Einstellungen prüfen.");
        antwortquote.handlung("Die Heizung läuft unabhängig davon weiter, es fehlen nur Messwerte. Hält es an, "
                + "Adapter und Kabel am CAN-Bus prüfen.");
        starts.handlung("Eine einzelne Stunde: nichts tun. Kommt die Warnung über Tage, die Einstellungen prüfen "
                + "(Wärmebedarf, Heizkurve).");
        dienst.handlung("Die Heizung ist nicht betroffen, es fehlen nur Daten. Die genannte Prüfung auf der "
                + "Statusseite ansehen; liefert ein Zähler aus Home Assistant kurz nichts, endet das meist von "
                + "selbst.");
    }

    /**
     * Texts and delays of the warnings that depend on a threshold
     */
    private void regelnSetzen() {
        hochdruck.regel("Hochdruck im Kältekreis über " + kurz(hochdruckMax)
                + " bar; der Hochdruckwächter der WPL ACS schaltet bei 45 bar ab. Meist fließt zu wenig Heizwasser "
                + "durch die Wärmepumpe (Heizkreise zu, Luft, Pumpe)." + erfahrung(Erfahrungswerte.HOCHDRUCK),
                Duration.ofMinutes(1));
        spreizung.regel("Vorlauf mehr als " + kurz(spreizungMax)
                + " K über dem Rücklauf, 5 Minuten lang bei laufendem Verdichter (Soll 5 K). Es fließt zu wenig "
                + "Heizwasser durch die Wärmepumpe: Heizkreise, Entlüftung und Pumpe prüfen; dann steigen meist auch "
                + "Vorlauf und Hochdruck stark an.", Duration.ofMinutes(5));
        druck.regel("Heizungsdruck unter " + zahl(druckMin)
                + " bar. Wasser nachfüllen; die Warnung endet ab " + zahl(druckMin + DRUCK_HYSTERESE_BAR) + " bar.",
                Duration.ofMinutes(5));
        druckHoch.regel("Heizungsdruck über " + zahl(druckMax)
                + " bar, z. B. zu viel nachgefüllt oder Ausdehnungsgefäß ohne Vordruck. Das Sicherheitsventil öffnet "
                + "meist bei 3 bar; die Warnung endet ab " + zahl(druckMax - DRUCK_HYSTERESE_BAR) + " bar.",
                Duration.ofMinutes(5));
        keinHeizbetrieb.regel("Der Verdichter lief " + kurz(frostStunden)
                + " Stunden nicht, bei im Mittel unter " + kurz(frostAussentemp) + " °C außen. Störung im Display "
                + "des WPM, EVU-Sperre und Sicherungen prüfen." + erfahrung(Erfahrungswerte.FROST_PAUSE),
                Duration.ZERO);
        druckAbfall.regel("Der Heizungsdruck lag im Mittel der letzten 24 Stunden "
                + "mehr als " + zahl(druckAbfallMax) + " bar unter dem Mittel der 24 Stunden davor. Hinweis auf ein "
                + "Leck: Heizkreisverteiler, Sicherheitsventil und Wärmepumpe auf Wasser prüfen."
                + erfahrung(Erfahrungswerte.DRUCKABFALL), Duration.ZERO);
        niederdruck.regel("Niederdruck im Kältekreis unter " + kurz(niederdruckMin)
                + " bar, 10 Minuten lang bei laufendem Verdichter. Hinweis auf zu wenig Kältemittel oder einen "
                + "vereisten Verdampfer." + erfahrung(Erfahrungswerte.NIEDERDRUCK), Duration.ofMinutes(10));
        heissgas.regel("Heißgastemperatur über " + kurz(heissgasMax)
                + " °C, 5 Minuten lang. Die Wärmepumpe begrenzt sie selbst (BEGRENZUNG_HEISSGASTEMPERATUR, bei der "
                + "WPL 17 110 °C). Zu wenig Kältemittel ist wahrscheinlich, wenn zugleich die Überhitzung mehr als "
                + kurz(UEBERHITZUNG_UEBER_SOLL_K) + " K über dem Soll liegt und das Expansionsventil mindestens "
                + kurz(EXV_WEIT_OFFEN_PROZENT) + " % offen ist; sonst ist es hohe Last, etwa Vollgas bei Frost "
                + "mit vereistem Verdampfer kurz vor einer Abtauung." + erfahrung(Erfahrungswerte.HEISSGAS),
                Duration.ofMinutes(5));
        abtauung.regel("Eine Abtauung läuft länger als " + abtauungMinuten
                + " Minuten. Verdampfer auf Eis und den Ablauf des Tauwassers prüfen."
                + erfahrung(Erfahrungswerte.ABTAUUNG), Duration.ofMinutes(abtauungMinuten));
        spannung.regel("Spannung am Inverter unter " + kurz(spannungMin) + " oder über "
                + kurz(spannungMax) + " V, 5 Minuten lang." + erfahrung(Erfahrungswerte.SPANNUNG),
                Duration.ofMinutes(5));
        antwortquote.regel("Weniger als " + kurz(antwortquoteMin)
                + " % der Anfragen beantwortet, 10 Minuten lang. Hinweis auf Probleme am CAN-Bus.",
                Duration.ofMinutes(10));
        starts.regel("Mehr als " + startsProStundeMax
                + " Verdichterstarts in der letzten Stunde (Takten)." + erfahrung(Erfahrungswerte.STARTS),
                Duration.ZERO);
    }

    /**
     * Takes over a threshold saved on the configuration page, without a restart
     *
     * @param name setting, e.g. warnung.heizungsdruck.min
     * @param wert value as in the file
     * @return false if the setting is not a threshold of this class
     */
    public synchronized boolean schwelleSetzen(String name, String wert) {
        // An empty value means the default, that is only read at the start
        if (wert == null || wert.isBlank()) {
            return false;
        }
        double w;
        try {
            w = Double.parseDouble(wert.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return false;
        }
        switch (name) {
            case "warnung.heizungsdruck.min" -> druckMin = w;
            case "warnung.heizungsdruck.max" -> druckMax = w;
            case "warnung.antwortquote.min" -> antwortquoteMin = w;
            case "warnung.starts.proStunde" -> startsProStundeMax = (int) Math.round(w);
            case "warnung.hochdruck.max" -> hochdruckMax = w;
            case "warnung.spreizung.max" -> spreizungMax = w;
            case "warnung.frost.aussentemp" -> frostAussentemp = w;
            case "warnung.frost.stunden" -> {
                frostStunden = w;
                frostOhneLauf = Duration.ofMinutes(Math.round(w * 60));
            }
            case "warnung.heizungsdruck.abfall" -> druckAbfallMax = w;
            case "warnung.niederdruck.min" -> niederdruckMin = w;
            case "warnung.heissgas.max" -> heissgasMax = w;
            case "warnung.abtauung.minuten" -> abtauungMinuten = (int) Math.round(w);
            case "warnung.spannung.min" -> spannungMin = w;
            case "warnung.spannung.max" -> spannungMax = w;
            default -> {
                return false;
            }
        }
        regelnSetzen();
        logger.info("Threshold taken over without a restart: " + name + " = " + wert);
        return true;
    }

    public List<Warnung> getWarnungen() {
        return List.of(druck, druckHoch, druckAbfall, keinHeizbetrieb, hochdruck, niederdruck, heissgas, spreizung,
                abtauung, spannung, heizstab, antwortquote, starts, dienst);
    }

    /**
     * Up to five changes of the settings seen since the start of the service, the newest first
     */
    public synchronized List<String> getEinstellungsaenderungen() {
        return List.copyOf(einstellungsaenderungen);
    }

    /**
     * Compares the settings with the values known before, 5 minutes after the start and then every hour. After a
     * start the values stored in InfluxDB are the reference, so a change while the service was stopped is found too.
     */
    @Scheduled(initialDelay = 300000, fixedRate = 3600000)
    public synchronized void einstellungenPruefen() {
        List<String> geaendert = new ArrayList<>();
        Instant jetzt = Instant.now();
        for (Waermepumpe.Einstellung einstellung : wp.getEinstellungen()) {
            Double wert;
            try {
                ValueContainer<Double> container = einstellung.wert().call();
                if (container.getTimestamp().isBefore(jetzt.minus(Waermepumpe.MAX_AGE_3600))) {
                    continue;
                }
                wert = container.getValue();
            } catch (Exception e) {
                continue;
            }
            Double vorher = einstellungen.get(einstellung.name());
            if (vorher == null && influx.isAktiv()) {
                try {
                    vorher = influx.letzterWert("Einstellung_" + einstellung.name());
                } catch (Exception e) {
                    // no reference, the next hour compares with this value
                }
            }
            einstellungen.put(einstellung.name(), wert);
            String aenderung = aenderung(einstellung, vorher, wert);
            if (aenderung != null) {
                geaendert.add(aenderung);
            }
        }
        if (!geaendert.isEmpty()) {
            String text = String.join("\n", geaendert);
            logger.warn("Settings changed: " + text.replace("\n", "; "));
            mail.sendAlert("Wärmepumpe: Einstellung geändert", "Geänderte Einstellungen im Wärmepumpenmanager:\n"
                    + text + "\n\nDie Auswirkung zeigen der Vergleich Einstellung Wärmebedarf und die Starts auf der "
                    + "Statusseite.");
            String zeit = Fehlerliste.ZEITFORMAT.format(jetzt.atZone(ZoneId.systemDefault()));
            for (String aenderung : geaendert) {
                einstellungsaenderungen.addFirst(zeit + " " + aenderung);
            }
            while (einstellungsaenderungen.size() > 5) {
                einstellungsaenderungen.removeLast();
            }
        }
    }

    /**
     * Text of a change, e.g. "Steigung Heizkurve: 0,35 → 0,40", null if the value is unchanged or unknown before
     */
    static String aenderung(Waermepumpe.Einstellung einstellung, Double vorher, double wert) {
        if (vorher == null || Math.abs(vorher - wert) < 1e-6) {
            return null;
        }
        if (einstellung.anzeige() != null) {
            return einstellung.label() + ": " + einstellung.text(vorher) + " → " + einstellung.text(wert);
        }
        String format = "%." + einstellung.decimals() + "f";
        String einheit = einstellung.unit().isEmpty() ? "" : " " + einstellung.unit();
        return einstellung.label() + ": " + String.format(Locale.GERMANY, format, vorher) + " → "
                + String.format(Locale.GERMANY, format, wert) + einheit;
    }

    /**
     * The checks over the network from the last run every minute, the others (writing to InfluxDB, USB adapter,
     * mail, Pushover, MQTT) with the current state: they only read what the service already knows. Empty before
     * the first run 30 s after the start.
     */
    public List<Pruefung> getPruefungen() {
        if (geprueft == null) {
            return List.of();
        }
        List<Pruefung> liste = new ArrayList<>(netz);
        liste.addAll(laufend());
        return liste;
    }

    /**
     * Checks from the state of the service, cheap enough for every page
     */
    private List<Pruefung> laufend() {
        List<Pruefung> liste = new ArrayList<>();
        if (influx.isAktiv()) {
            liste.add(schreiben());
        }
        liste.add(adapter());
        boolean mailOk = mail.isKonfiguriert() && mail.getLetzterFehler() == null;
        liste.add(new Pruefung("Mail", mailOk, !mail.isKonfiguriert() ? "nicht eingerichtet"
                : mail.getLetzterFehler() == null ? "OK" : "letzte Mail fehlgeschlagen: " + mail.getLetzterFehler(),
                "Warnmails an stbl.mail.to über spring.mail.host. Ohne Mail stehen die Warnungen nur hier."));
        // Pushover and MQTT are optional, they are only listed once they are set up
        if (pushover.isKonfiguriert()) {
            liste.add(new Pruefung("Pushover", pushover.getLetzterFehler() == null,
                    pushover.getLetzterFehler() == null ? "OK"
                            : "letzte Nachricht fehlgeschlagen: " + pushover.getLetzterFehler(),
                    "Warnungen zusätzlich als Push-Nachricht über pushover.net."));
        }
        if (mqtt.isKonfiguriert()) {
            liste.add(mqttPruefung());
        }
        return liste;
    }

    static final String MQTT = "Home Assistant (MQTT)";

    private Pruefung mqttPruefung() {
        Instant letzte = mqtt.getLetzteNachricht();
        String fehler = mqtt.getLetzterFehler();
        return new Pruefung(MQTT, fehler == null, fehler != null ? "Fehler: " + fehler
                : letzte == null ? "verbindet …" : "OK, gesendet " + SignalService.UHRZEIT.format(letzte),
                "Werte alle 30 s an den MQTT-Broker, in Home Assistant als Gerät „Wärmepumpe“.");
    }

    public Instant getGeprueft() {
        return geprueft;
    }

    /**
     * Checks the values every minute, from the second minute after the start
     */
    @Scheduled(initialDelay = 120000, fixedRate = 60000)
    public synchronized void pruefen() {
        Instant jetzt = Instant.now();
        // Every value is used only while it is current: the getters return the last answer however old, and with a
        // dead CAN bus a frozen speed would count as a running compressor and a frozen defrost as a long one
        try {
            double bar = frisch(wp.getHeizungsdruck(), jetzt);
            melden(druck, bar < druckMin + (druck.isAktiv() ? DRUCK_HYSTERESE_BAR : 0),
                    "Heizungsdruck " + zahl(bar) + " bar", jetzt);
            melden(druckHoch, bar > druckMax - (druckHoch.isAktiv() ? DRUCK_HYSTERESE_BAR : 0),
                    "Heizungsdruck " + zahl(bar) + " bar", jetzt);
            merken(druckVerlauf, new Messung(jetzt, bar), DRUCK_FENSTER.multipliedBy(2));
            Double letzte = mittel(druckVerlauf, jetzt.minus(DRUCK_FENSTER), jetzt);
            Double davor = mittel(druckVerlauf, jetzt.minus(DRUCK_FENSTER.multipliedBy(2)), jetzt.minus(DRUCK_FENSTER));
            if (letzte != null && davor != null) {
                double grenze = druckAbfallMax - (druckAbfall.isAktiv() ? ABFALL_HYSTERESE_BAR : 0);
                melden(druckAbfall, davor - letzte > grenze,
                        "Heizungsdruck im Mittel " + zahl(letzte) + " bar, 24 Stunden davor " + zahl(davor) + " bar",
                        jetzt);
            }
        } catch (Exception e) {
            // no current value, keep the state
        }
        boolean laeuft = false;
        try {
            laeuft = frisch(wp.getVerdichterDrehzahl(), jetzt) > 0;
        } catch (Exception e) {
            // unknown or outdated, counts as not running
        }
        if (laeuft || letzterLauf == null) {
            letzterLauf = jetzt;
        }
        try {
            merken(aussentempVerlauf, new Messung(jetzt, frisch(wp.getAussentemp(), jetzt)), frostOhneLauf);
            Double aussen = mittel(aussentempVerlauf, jetzt.minus(frostOhneLauf), jetzt);
            if (aussen != null) {
                melden(keinHeizbetrieb, keinHeizbetrieb(letzterLauf, aussen, jetzt, frostOhneLauf, frostAussentemp),
                        "Kein Verdichterlauf seit " + Fehlerliste.ZEITFORMAT.format(letzterLauf.atZone(
                                ZoneId.systemDefault())) + ", außen im Mittel " + kurz(aussen) + " °C", jetzt);
            }
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            double bar = frisch(wp.getNiederdruck(), jetzt);
            melden(niederdruck, laeuft && bar < niederdruckMin, "Niederdruck " + kurz(bar) + " bar", jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            double grad = frisch(wp.getHeissgasTemp(), jetzt);
            String text = grad > heissgasMax
                    ? heissgasText(grad, wert(wp::getVerdichterDrehzahl), wert(wp::getIstUeberhitzung),
                    wert(wp::getSollUeberhitzung), wert(wp::getOeffnungsgradExv))
                    : "Heißgas " + kurz(grad) + " °C";
            melden(heissgas, grad > heissgasMax, text, jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            melden(abtauung, frisch(wp.isAbtauung(), jetzt), "Abtauung läuft", jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            double volt = frisch(wp.getSpannungInverter(), jetzt);
            melden(spannung, volt < spannungMin || volt > spannungMax, "Spannung " + kurz(volt) + " V", jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            double bar = frisch(wp.getHochdruck(), jetzt);
            melden(hochdruck, bar > hochdruckMax, "Hochdruck " + zahl(bar) + " bar", jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            // Only while the compressor heats: during the defrost the flow is colder than the return
            double kelvin = frisch(wp.getSpreizung(), jetzt);
            melden(spreizung, laeuft && kelvin > spreizungMax, "Spreizung " + zahl(kelvin) + " K", jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            boolean an = frisch(wp.isDHC_1On(), jetzt) || frisch(wp.isDHC_2On(), jetzt);
            melden(heizstab, an, "Heizstab an", jetzt);
        } catch (Exception e) {
            // no current value, keep the state
        }
        try {
            double quote = can.minute(CanStatistik.Minute::antwortquote).getValue();
            // During the bus scan some devices leave unknown indices unanswered, that is no fault of the bus
            if (!can.getIndexScan().laeuft()) {
                melden(antwortquote, quote < antwortquoteMin, "Antwortquote " + (int) quote + " %", jetzt);
            }
        } catch (Exception e) {
            // no complete minute yet
        }
        try {
            Integer proStunde = startsInDerLetztenStunde(startsVerlauf, frischerWert(wp.getVerdichterStarts(), jetzt), jetzt);
            if (proStunde != null) {
                melden(starts, proStunde > startsProStundeMax, proStunde + " Starts in der letzten Stunde", jetzt);
            }
        } catch (Exception e) {
            // no current value, keep the state
        }
        // Not for the mail (it would report itself) and MQTT: Home Assistant restarts after every update, the
        // connection comes back by itself
        List<String> fehler = getPruefungen().stream().filter(p -> !p.ok() && !p.name().equals("Mail")
                        && !p.name().equals(MQTT))
                .map(p -> p.name() + ": " + p.text()).toList();
        melden(dienst, !fehler.isEmpty(), String.join("; ", fehler), jetzt);
    }

    // The values come every 20 or 60 s; older than this they are not judged
    static final Duration MAX_ALTER_WERT = Duration.ofMinutes(5);

    /**
     * The value if it was received within MAX_ALTER_WERT, otherwise an exception like a missing value
     */
    static <T extends java.io.Serializable> T frisch(ValueContainer<T> wert, Instant jetzt) throws KeinMesswert {
        return frischerWert(wert, jetzt).getValue();
    }

    static <T extends java.io.Serializable> ValueContainer<T> frischerWert(ValueContainer<T> wert, Instant jetzt) throws KeinMesswert {
        if (wert == null || wert.getValue() == null || wert.getTimestamp() == null
                || wert.getTimestamp().isBefore(jetzt.minus(MAX_ALTER_WERT))) {
            throw new KeinMesswert("kein aktueller Wert");
        }
        return wert;
    }

    private void melden(Warnung warnung, boolean bedingung, String text, Instant jetzt) {
        boolean war = warnung.isAktiv();
        if (warnung.pruefen(bedingung, text, jetzt)) {
            logger.warn("Warning " + warnung.getName() + ": " + text);
            mail.sendAlert("Wärmepumpe: " + warnung.getName(), meldung(text, bisher(warnung, jetzt),
                    warnung.getHandlung(), warnung.getRegel()));
            speichern(warnung, 1, jetzt);
        } else if (war && !warnung.isAktiv()) {
            speichern(warnung, 0, jetzt);
        }
    }

    // The earlier warnings of the same kind are read this far back
    private static final Duration RUECKBLICK = Duration.ofDays(365);
    private static final java.time.format.DateTimeFormatter ZEITPUNKT = java.time.format.DateTimeFormatter
            .ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.of("Europe/Berlin"));

    /**
     * Stores start (1) and end (0) of a warning as WP_Warnung_<name>, e.g. WP_Warnung_HeissgasHeiss, so the next
     * mail can say how often it came before and how long it lasted
     */
    private void speichern(Warnung warnung, int wert, Instant jetzt) {
        try {
            if (influx != null && influx.isAktiv()) {
                influx.storePoints(List.of(influx.createPoint("Warnung_" + Zustand.schluessel(warnung.getName()),
                        new ValueContainer<>((double) wert, jetzt))));
            }
        } catch (Exception e) {
            logger.warn("Warning could not be stored: " + e.getMessage());
        }
    }

    /**
     * Sentence about the earlier warnings of this kind, empty if they cannot be read
     */
    private String bisher(Warnung warnung, Instant jetzt) {
        try {
            if (influx == null || !influx.isAktiv()) {
                return "";
            }
            return bisher(influx.werte("from(bucket: \"" + influx.getBucket() + "\") |> range(start: -"
                    + RUECKBLICK.toDays() + "d) |> filter(fn: (r) => r._measurement == \"WP_Warnung_"
                    + Zustand.schluessel(warnung.getName()) + "\" and r._field == \"value\")"));
        } catch (Exception e) {
            logger.warn("Earlier warnings could not be read: " + e.getMessage());
            return "";
        }
    }

    /**
     * "In den letzten 12 Monaten 3-mal, zuletzt am 16.12.2026 21:08. Sie endete nach 20 min bis 3 h." from the
     * stored starts (1) and ends (0) sorted by time; a start without an end (restart of the service) has no duration
     */
    static String bisher(Map<Instant, Double> punkte) {
        List<Instant> beginn = new ArrayList<>();
        List<Duration> dauer = new ArrayList<>();
        Instant offen = null;
        for (Map.Entry<Instant, Double> p : punkte.entrySet()) {
            if (p.getValue() >= 1) {
                beginn.add(p.getKey());
                offen = p.getKey();
            } else if (offen != null) {
                dauer.add(Duration.between(offen, p.getKey()));
                offen = null;
            }
        }
        if (beginn.isEmpty()) {
            return "Keine frühere Meldung dieser Art in den gespeicherten Daten der letzten 12 Monate.";
        }
        StringBuilder s = new StringBuilder("In den letzten 12 Monaten " + beginn.size() + "-mal, zuletzt am "
                + ZEITPUNKT.format(beginn.getLast()) + ".");
        if (!dauer.isEmpty()) {
            Duration min = dauer.stream().min(Duration::compareTo).orElseThrow();
            Duration max = dauer.stream().max(Duration::compareTo).orElseThrow();
            s.append(" Sie endete nach ").append(dauer(min));
            if (!dauer(min).equals(dauer(max))) {
                s.append(" bis ").append(dauer(max));
            }
            s.append(".");
        }
        return s.toString();
    }

    /**
     * Text of the mail: what was measured, how often it came before, what to do and the rule
     */
    static String meldung(String text, String bisher, String handlung, String regel) {
        StringBuilder s = new StringBuilder("Gemessen: ").append(text);
        if (bisher != null && !bisher.isEmpty()) {
            s.append("\n\nBisher: ").append(bisher);
        }
        if (handlung != null && !handlung.isEmpty()) {
            s.append("\n\nWas tun: ").append(handlung);
        }
        if (regel != null && !regel.isEmpty()) {
            s.append("\n\nRegel: ").append(regel);
        }
        return s.toString();
    }

    /**
     * True if the compressor did not run for the given time while the mean outdoor temperature was below the limit
     */
    static boolean keinHeizbetrieb(Instant letzterLauf, double aussenMittel, Instant jetzt, Duration ohneLauf,
                                   double grenze) {
        return !letzterLauf.isAfter(jetzt.minus(ohneLauf)) && aussenMittel < grenze;
    }

    /**
     * Adds the value and removes the values older than the given time span
     */
    static void merken(Deque<Messung> verlauf, Messung messung, Duration spanne) {
        verlauf.addLast(messung);
        while (verlauf.peekFirst().zeit().isBefore(messung.zeit().minus(spanne))) {
            verlauf.removeFirst();
        }
    }

    /**
     * Mean of the values from (exclusive) to (inclusive), null if there are values for less than 80 % of the
     * minutes, e.g. right after the start of the service
     */
    static Double mittel(Deque<Messung> verlauf, Instant von, Instant bis) {
        double summe = 0;
        int anzahl = 0;
        for (Messung messung : verlauf) {
            if (messung.zeit().isAfter(von) && !messung.zeit().isAfter(bis)) {
                summe += messung.wert();
                anzahl++;
            }
        }
        long minuten = Duration.between(von, bis).toMinutes();
        return anzahl == 0 || anzahl < MIN_ABDECKUNG * minuten ? null : summe / anzahl;
    }

    /**
     * Starts within the last hour from the counter, null until the counter was seen for 55 minutes. Keeps the
     * values of the last 65 minutes in the history.
     */
    static Integer startsInDerLetztenStunde(Deque<ValueContainer<Double>> verlauf, ValueContainer<Double> zaehler,
                                            Instant jetzt) {
        if (verlauf.isEmpty() || !verlauf.peekLast().getTimestamp().equals(zaehler.getTimestamp())) {
            verlauf.addLast(zaehler);
        }
        while (verlauf.size() > 1 && verlauf.peekFirst().getTimestamp().isBefore(jetzt.minus(Duration.ofMinutes(65)))) {
            verlauf.removeFirst();
        }
        ValueContainer<Double> aelter = null;
        for (ValueContainer<Double> wert : verlauf) {
            if (!wert.getTimestamp().isAfter(jetzt.minus(Duration.ofMinutes(55)))) {
                aelter = wert;
            }
        }
        if (aelter == null) {
            return null;
        }
        // The counter of the heat pump is reset only by a service technician, a smaller value counts as 0
        return (int) Math.max(0, zaehler.getValue() - aelter.getValue());
    }

    /**
     * Checks InfluxDB over the network (if it is used) 30 s after the start and then every minute, and keeps a
     * snapshot of all checks for the warning about the service. A few small queries, each only the last value.
     */
    @Scheduled(initialDelay = 30000, fixedRate = 60000)
    public void dienstPruefen() {
        List<Pruefung> liste = new ArrayList<>();
        if (influx.isAktiv()) {
            influxPruefen(liste);
        }
        netz = List.copyOf(liste);
        geprueft = Instant.now();
    }

    private void influxPruefen(List<Pruefung> liste) {
        boolean erreichbar = false;
        try {
            erreichbar = influx.erreichbar();
        } catch (Exception e) {
            // shown as not reachable
        }
        liste.add(new Pruefung("InfluxDB erreichbar", erreichbar, erreichbar ? "OK" : "keine Antwort",
                "Der Dienst erreicht den InfluxDB-Server unter influx.url."));
        liste.add(lesen("InfluxDB lesen", influx.getBucket(), "Lesen aus dem Bucket " + influx.getBucket()
                + ", nötig für die Verläufe und die Auswertungen."));
        String temperaturBucket = vergleich.getTemperaturBucket();
        if (temperaturBucket != null) {
            liste.add(lesen("Außentemperatur lesen", temperaturBucket, "Lesen der Außentemperatur aus dem Bucket "
                    + temperaturBucket + " für den Vergleich der Einstellung Wärmebedarf und die Tagesübersicht."));
        }
        // Home Assistant writes a value when it changes: the house meter and the outdoor temperature at least every
        // hour, a device counter only while it uses electricity (the wallbox stood still for up to 4.5 days)
        if (!leer(aussenEntity)) {
            Duration still = still("auswertung.aussentemp.alarm", WERT_STILL);
            if (!still.isZero()) {
                liste.add(aktuell("Außentemperatur aktuell", bucket(aussenBucket), "°C", aussenEntity, still,
                        "Die Außentemperatur aus Home Assistant (" + aussenEntity + ") für Tagesübersicht, Zustand "
                                + "und die Heizgradtage im Jahresvergleich; Warnung nach " + still.toHours()
                                + " Stunden ohne Wert, einstellbar."));
            }
        }
        if (!leer(hauszaehler)) {
            Duration still = still("auswertung.haushalt.alarm", WERT_STILL);
            if (!still.isZero()) {
                liste.add(aktuell("Hauszähler aktuell", bucket(haushaltBucket), "kWh", hauszaehler, still,
                        "Der Netzbezug aus Home Assistant (" + hauszaehler + ") für den Jahresvergleich; Warnung "
                                + "nach " + still.toHours() + " Stunden ohne Wert, einstellbar."));
            }
        }
        if (!leer(pvErtrag)) {
            Duration still = still("auswertung.pv.alarm", Duration.ofHours(24));
            if (!still.isZero()) {
                liste.add(aktuell("PV-Ertrag aktuell", bucket(haushaltBucket), "kWh", pvErtrag, still,
                        "Der Ertrag der PV-Anlage (" + pvErtrag + ") für den Verbrauch im Jahresvergleich; Warnung "
                                + "nach " + still.toHours() + " Stunden ohne Wert, einstellbar."));
            }
        }
        if (geraete != null) {
            for (Geraete.Geraet g : geraete.getListe()) {
                Integer stunden = konfiguration == null ? null : konfiguration.alarmStunden(g.zaehler());
                Duration still = stunden == null ? GERAET_STILL : Duration.ofHours(stunden);
                if (!g.zaehler().isEmpty() && !still.isZero()) {
                    liste.add(aktuell("Zähler " + g.name() + " aktuell", bucket(haushaltBucket), "kWh", g.zaehler(),
                            still, "Der Zähler " + g.zaehler() + " für den Jahresvergleich. Er meldet nur, wenn "
                                    + "Strom fließt, deshalb erst nach " + still.toHours() + " Stunden ohne Wert "
                                    + "eine Warnung (Shelly offline, Entity umbenannt); einstellbar je Gerät."));
                }
            }
        }
    }

    // Without a new value for this long a value from Home Assistant counts as missing
    static final Duration WERT_STILL = Duration.ofHours(2);
    static final Duration GERAET_STILL = Duration.ofDays(10);
    private static final java.util.regex.Pattern ENTITY = java.util.regex.Pattern.compile("[A-Za-z0-9_]{1,64}");

    /**
     * Hours from the setting, the given time without the configuration (tests)
     */
    private Duration still(String feld, Duration ohne) {
        return konfiguration == null ? ohne : Duration.ofHours(konfiguration.stunden(feld));
    }

    private static boolean leer(String s) {
        return s == null || s.isBlank();
    }

    private String bucket(String bucket) {
        return leer(bucket) ? influx.getBucket() : bucket.trim();
    }

    /**
     * Checks that a value from Home Assistant has a reading newer than maxAlter
     */
    private Pruefung aktuell(String name, String bucket, String einheit, String entity, Duration maxAlter,
                             String erklaerung) {
        String e = entity.trim();
        if (!ENTITY.matcher(e).matches() || !InfluxController.bucketName(bucket)) {
            return new Pruefung(name, false, "ungültiger Name " + e, erklaerung);
        }
        try {
            Map<Instant, Double> werte = influx.werte("from(bucket: \"" + bucket + "\") |> range(start: -30d)"
                    + " |> filter(fn: (r) => r._measurement == \"" + einheit + "\" and r._field == \"value\""
                    + " and r.entity_id == \"" + e + "\") |> last()");
            Instant letzte = werte.keySet().stream().max(Instant::compareTo).orElse(null);
            return aktuellPruefung(name, letzte, Instant.now(), maxAlter, erklaerung);
        } catch (Exception ex) {
            return new Pruefung(name, false, "nicht lesbar: " + ex.getMessage(), erklaerung);
        }
    }

    static Pruefung aktuellPruefung(String name, Instant letzte, Instant jetzt, Duration maxAlter, String erklaerung) {
        if (letzte == null) {
            return new Pruefung(name, false, "seit über 30 Tagen kein Wert", erklaerung);
        }
        Duration alter = Duration.between(letzte, jetzt);
        return new Pruefung(name, alter.compareTo(maxAlter) <= 0, (alter.compareTo(maxAlter) <= 0
                ? "letzter Wert vor " : "seit ") + dauer(alter) + (alter.compareTo(maxAlter) <= 0 ? "" : " kein Wert"),
                erklaerung);
    }

    /**
     * Age as "12 min", "5 h" or "3 Tagen"/"1 Tag"
     */
    static String dauer(Duration d) {
        if (d.toMinutes() < 120) {
            return Math.max(0, d.toMinutes()) + " min";
        }
        if (d.toHours() < 48) {
            return d.toHours() + " h";
        }
        return d.toDays() + " Tagen";
    }

    private Pruefung lesen(String name, String bucket, String erklaerung) {
        try {
            influx.lesen(bucket);
            return new Pruefung(name, true, "OK", erklaerung);
        } catch (Exception e) {
            return new Pruefung(name, false, e.getMessage(), erklaerung);
        }
    }

    private Pruefung schreiben() {
        String erklaerung = "Schreiben der Messwerte, alle 20 s gesammelt und alle 5 s gesendet.";
        Instant erfolg = influx.getLetzterSchreiberfolg();
        Instant fehler = influx.getLetzterSchreibfehler();
        if (fehler != null && (erfolg == null || fehler.isAfter(erfolg))) {
            return new Pruefung("InfluxDB schreiben", false, influx.getSchreibfehler(), erklaerung);
        }
        if (erfolg == null) {
            // Right after the start or without values from the heat pump, not an error of InfluxDB
            return new Pruefung("InfluxDB schreiben", true, "noch nichts geschrieben", erklaerung);
        }
        return new Pruefung("InfluxDB schreiben", true, "OK", erklaerung);
    }

    private Pruefung adapter() {
        String erklaerung = "USBtin verbunden und Antwort der Wärmepumpe innerhalb der letzten "
                + MAX_OHNE_ANTWORT.toSeconds() + " s.";
        if (!can.getStatistik().isVerbunden()) {
            return new Pruefung("USB-Adapter", false, "nicht verbunden", erklaerung);
        }
        Instant antwort = can.getStatistik().getLetzteAntwort();
        if (antwort == null || antwort.isBefore(Instant.now().minus(MAX_OHNE_ANTWORT))) {
            return new Pruefung("USB-Adapter", false, "keine Antwort der Wärmepumpe", erklaerung);
        }
        return new Pruefung("USB-Adapter", true, "OK", erklaerung);
    }

    /**
     * Text of the hot gas warning: with superheat and EXV it tells too little refrigerant (superheat far above its
     * setpoint although the EXV is wide open) from high load (superheat on its setpoint, e.g. full speed in frost).
     * Unknown values are left out.
     */
    static String heissgasText(double grad, Double hz, Double ueberhitzung, Double ueberhitzungSoll, Double exv) {
        StringBuilder text = new StringBuilder("Heißgas " + kurz(grad) + " °C");
        if (hz != null) {
            text.append(" bei ").append(kurz(hz)).append(" Hz");
        }
        if (ueberhitzung == null || ueberhitzungSoll == null || exv == null) {
            return text.toString();
        }
        text.append(", Überhitzung ").append(kurz(ueberhitzung)).append(" K (Soll ").append(kurz(ueberhitzungSoll))
                .append(" K), Expansionsventil ").append(kurz(exv)).append(" % offen: ");
        if (ueberhitzung > ueberhitzungSoll + UEBERHITZUNG_UEBER_SOLL_K && exv >= EXV_WEIT_OFFEN_PROZENT) {
            text.append("Verdacht auf zu wenig Kältemittel, Kundendienst prüfen lassen.");
        } else {
            text.append("Kältekreis regelt normal, hohe Last.");
        }
        return text.toString();
    }

    /**
     * Current value of the heat pump for the text of a warning, or null if unknown or older than five minutes
     */
    private static Double wert(java.util.concurrent.Callable<ValueContainer<Double>> abfrage) {
        try {
            ValueContainer<Double> c = abfrage.call();
            if (c == null || c.getValue() == null || c.getTimestamp() == null
                    || c.getTimestamp().isBefore(Instant.now().minus(MAX_ALTER_TEXT))) {
                return null;
            }
            return c.getValue();
        } catch (Exception e) {
            return null;
        }
    }

    private static String zahl(double wert) {
        return String.format(Locale.GERMANY, "%.2f", wert);
    }

    /**
     * Number with at most one decimal, without ",0", e.g. "4" or "2,5"
     */
    static String kurz(double wert) {
        return String.format(Locale.GERMANY, "%.1f", wert).replace(",0", "");
    }
}
