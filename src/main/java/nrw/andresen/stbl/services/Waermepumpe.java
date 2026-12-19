package nrw.andresen.stbl.services;

import de.fischl.usbtin.USBtinException;
import nrw.andresen.stbl.services.can.ElsterBetriebsstatus;
import nrw.andresen.stbl.services.can.ElsterMessage;
import nrw.andresen.stbl.services.can.ValueContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.function.DoubleFunction;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static nrw.andresen.stbl.services.can.ElsterTable.*;

/**
 * Values of the heat pump from the latest CAN answers, the values calculated from them and the requests that keep
 * them current
 */
@Component
public class Waermepumpe {

    @Autowired(required = false)
    private Anlage anlage;

    @Autowired
    private CanBus can;
    // Specific heat capacity of water in kJ/(kg*K)
    private static final double WAERMEKAPAZITAET_WASSER = 4.19;
    // Real power = WIRKLEISTUNG_STEIGUNG * apparent power - WIRKLEISTUNG_OFFSET_W, fitted from about 2300
    // compressor starts and stops in the house meter 2024 and 2025. The share rises with the load.
    static final double WIRKLEISTUNG_STEIGUNG = 1.24;
    static final double WIRKLEISTUNG_OFFSET_W = 270;
    // Limits of the share, below 500 VA there is no data, above 1000 VA the real power reaches the apparent power
    static final double WIRKLEISTUNGSANTEIL_MIN = 0.7;
    static final double WIRKLEISTUNGSANTEIL_MAX = 1.0;
    // The electric counter of the heat pump counts 0.83 (2024) and 0.85 (2025) of the real energy
    static final double STROMZAEHLER_KORREKTUR = 1.2;
    // Values older than two request cycles are not stored
    static final Duration MAX_AGE_20 = Duration.ofSeconds(45);
    static final Duration MAX_AGE_60 = Duration.ofSeconds(130);
    static final Duration MAX_AGE_3600 = Duration.ofMinutes(130);
    // Heat output and efficiency are calculated only after the start phase, while starting the compressor runs up to
    // 40 Hz, the pump already runs and the single values do not fit together
    private static final Duration ANLAUFZEIT = Duration.ofSeconds(60);
    // Defrost by reversing the cycle (seen 2026-09-25): the EXV opens to 100 % (about 20 % while heating), then the
    // compressor runs about 40 s with 50 Hz and heats the evaporator above the flow temperature. Heat is taken from
    // the heating water and the pump runs with 30 l/min, the calculated heat output is meaningless.
    private static final double ABTAUUNG_EXV_PROZENT = 90;
    // The EXV also opens to 100 % for a few seconds at every start after a long standstill (seen 2026-09-25/26), it
    // means defrost only if the compressor stopped shortly before (1.2 and 1.3 min at the defrosts on 2026-09-25)
    private static final Duration ABTAUUNG_MAX_STILLSTAND = Duration.ofMinutes(5);
    // While defrosting the evaporator is 15 K above the flow, at a start after standstill it can be about as warm as
    // the flow (3 K below on 2026-09-26 06:00)
    private static final double ABTAUUNG_VERDAMPFER_UEBER_VORLAUF_K = 5;
    // Heat output and efficiency are not calculated during the defrost and this time after it
    private static final Duration ABTAUUNG_NACHLAUF = Duration.ofSeconds(60);
    // The four parts of an energy counter are answered within milliseconds; parts from different request cycles do not
    // fit together, e.g. the new sum and the old day value at midnight would add the day twice
    private static final Duration ZAEHLER_GLEICHZEITIG = Duration.ofSeconds(10);
    // Manager, heat pump as seen by the manager and as external access, the latter also provides counters and settings
    private static final int MANAGER = 0x180;
    private static final int WAERMEPUMPE = 0x500;
    private static final int HEIZMODUL = 0x514;
    // The heat pump manager itself, called Manager on the CAN page; 0x180 above is the heating controller part
    private static final int WP_MANAGER = 0x480;
    private static final short[] BETRIEBSWERTE_HEIZMODUL = {
            LZ_VERDICHTER_HEIZEN, LZ_VERDICHTER_ABTAUEN, ZEIT_LETZTE_ABTAUUNG, VERDICHTER_STARTS_K, VERDICHTER_STARTS,
            SOLLDREHZAHL_VERDICHTER, SOLL_UEBERHITZUNG, IST_UEBERHITZUNG,
            ISTDREHZAHL_LUEFTER, SOLLDREHZAHL_LUEFTER, UMGEBUNGSTEMPERATUR_INVERTER, TEMPERATUR_INV_VERDICHTER
    };
    private static final short[] EINSTELLUNGEN_HEIZMODUL = {
            AUSLEGUNGSTEMPERATUR, WAERMEBEDARF, SOLLSPREIZUNG, BIVALENZTEMPERATUR_HZG, EINSATZGRENZE_HZG,
            SILENT_LEISTUNG, SILENT_LUEFTER, RAUMSOLLTEMP_I, RAUMSOLLTEMP_NACHT, HEIZKURVE, HZK_KURVENABSTAND,
            RAUMEINFLUSS, SPERRZEIT, MINDESTLAUFZEIT_WE, SCHALTWERKDYNAMIKZEIT, SW_AUSSENTEMP, AUSSEN_FROSTTEMP,
            MAX_HEIZUNG_TEMP, HEIZPROG_1_MO_FR, HEIZPROG_1_SA_SO
    };
    // Requested every 20 s from the manager, from the heat pump and from the external access
    private static final short[] MONITORING_MANAGER = {
            BETRIEBS_STATUS, ANZEIGE_HEIZUNGSDRUCK
    };
    private static final short[] MONITORING_WAERMEPUMPE = {
            TEST_OBJEKT_113_STROM_INVERTER, TEST_OBJEKT_112_SPANNUNG_INVERTER, ANZEIGE_HOCHDRUCK, ANZEIGE_NIEDERDRUCK,
            AUSSENTEMP, HEISSGAS_TEMP, VERDICHTER_DREHZAHL, VERDICHTER_EINTRITTSTEMP, VERDAMPFERTEMP, OELSUMPFTEMP,
            HILFSKESSELSOLL, TAUPUNKT_REFERENZ, TAUPUNKT_KOMPENSIERT, KONDENSATIONSTEMP
    };
    // The EXV every 20 s, the defrost with the fully open EXV lasts only about 1-2 minutes
    private static final short[] MONITORING_HEIZMODUL = {WPVORLAUFIST, RUECKLAUFISTTEMP, OEFFNUNGSGRAD_EXV};
    // Energy counters, each as sum and day value in MWh/kWh and kWh/Wh
    private static final short[] ZAEHLER_HEIZMODUL = {
            EL_AUFNAHMELEISTUNG_HEIZ_SUM_KWH, EL_AUFNAHMELEISTUNG_HEIZ_SUM_MWH,
            EL_AUFNAHMELEISTUNG_HEIZ_TAG_WH, EL_AUFNAHMELEISTUNG_HEIZ_TAG_KWH,
            WAERMEERTRAG_HEIZ_SUM_KWH, WAERMEERTRAG_HEIZ_SUM_MWH, WAERMEERTRAG_HEIZ_TAG_WH, WAERMEERTRAG_HEIZ_TAG_KWH,
            WAERMEERTRAG_2WE_HEIZ_TAG_WH, WAERMEERTRAG_2WE_HEIZ_TAG_KWH,
            WAERMEERTRAG_2WE_HEIZ_SUM_KWH, WAERMEERTRAG_2WE_HEIZ_SUM_MWH
    };
    // 0x500 and 0x514 answer the same run times of the heating element, 0x180 does not have them
    private static final short[] BETRIEBSWERTE_WAERMEPUMPE = {
            WP_WASSERVOLUMENSTROM, LAUFZEIT_DHC1, LAUFZEIT_DHC2, LAUFZEIT_DHC12, LUEFTERLEISTUNG_REL
    };

    /**
     * Value found by the bus scan whose meaning is unknown, requested every minute and stored raw as
     * WP_Roh_knoten_index to see later whether and how it changes with the operation
     */
    public record Rohwert(int knoten, short index) {

        public String name() {
            return String.format("Roh_%03X_%04X", knoten, index & 0xffff);
        }
    }

    static final Rohwert PUMPENSTATUS = new Rohwert(MANAGER, (short) 0x01d2);
    // The value is little endian, so 0x1000 arrives as 0x10 in the raw value
    static final int HEIZKREISPUMPE_BIT = 0x10;

    // Found by the bus scan on 2026-11-16 and still open after a day (2026-11-17): 0x0668 is linear to the outside
    // temperature of the manager (0 at 20 degC), 0x06c2-0x06c5 follow the compressor, 0x06a0 follows the fine flow
    // and 0x06ac the fine return at the manager, 0x0a37 at 0x480 is about 19. 0x06a0 is answered by 0x180 and 0x500
    // with different values, so the node is part of the key.
    public static final List<Rohwert> ROHWERTE = List.of(
            new Rohwert(WAERMEPUMPE, (short) 0x0668), new Rohwert(WAERMEPUMPE, (short) 0x06c2),
            new Rohwert(WAERMEPUMPE, (short) 0x06c3), new Rohwert(WAERMEPUMPE, (short) 0x06c4),
            new Rohwert(WAERMEPUMPE, (short) 0x06c5), new Rohwert(MANAGER, (short) 0x06a0),
            new Rohwert(MANAGER, (short) 0x06ac), new Rohwert(WP_MANAGER, (short) 0x0a37),
            // Since 2026-12-19: PUMPENSTATUS 0x01d2 is 0x1100 while the pump of the heat pump runs and 0x1000 at
            // standstill. Bit 0x0100 is the buffer loading pump in the hydraulic module, bit 0x1000 the pump of the
            // heating circuits behind the buffer (see isHeizkreispumpeOn); only 0x180 answers, 0x480 does not.
            // WP_PUMPENSTATUS 0xfdad is 0x0100 while the loading pump runs, HZK_PUMPE 0x0053 always 0.
            PUMPENSTATUS,
            new Rohwert(MANAGER, (short) 0xfdad), new Rohwert(MANAGER, (short) 0x0053));
    // The heat pump defrosts when the compensated dew point falls this far below the reference (2026-11-17)
    static final double ABTAU_SCHWELLE_K = 3.1;
    // The reference is the highest compensated dew point since the last defrost, taken from 10 minutes after a start
    // on; at standstill and around start and stop the compensated value jumps, so the margin is only meaningful from
    // then on while the compressor runs
    static final Duration ABTAU_RESERVE_AB = Duration.ofMinutes(11);
    // Value of the reference dew point after a defrost until it takes the first compensated value
    private static final double TAUPUNKT_WIRD_GELERNT = -39;

    // Time of the first received compressor speed above 0, null while the compressor stands still
    private volatile Instant verdichterLaeuftSeit;
    // Time of the last stop of the compressor, null if no stop was seen since the start of the service
    private volatile Instant verdichterGestopptUm;
    // Time of the last 20 s cycle with defrost signs, null if none seen since the start of the service
    private volatile Instant letzteAbtauung;
    // A defrost stops the compressor for 1 to 2 minutes (seen 2026-11-18); a run continues across a stop up to
    // this long with a defrost after the stop
    static final Duration ABTAU_PAUSE = Duration.ofMinutes(5);
    // Start of the run before the last stop as shown, defrosts included
    private volatile Instant laufBeginnVorher;
    // Start of the current run from the stored values after a start of the service, null if not known
    private volatile Instant laufBeginnGespeichert;
    // Highest energy per counter (key: index of the MWh counter), the reported sum may fall, see getEnergie
    private final Map<Short, Double> hoechsteEnergie = new ConcurrentHashMap<>();

    /**
     * Requests the values needed every 20 s
     */
    public void anfragen20() throws USBtinException {
        can.anfragen(MANAGER, MONITORING_MANAGER);
        can.anfragen(WAERMEPUMPE, MONITORING_WAERMEPUMPE);
        can.anfragen(HEIZMODUL, MONITORING_HEIZMODUL);
    }

    /**
     * Requests the counters and operating values, every minute
     */
    public void anfragen60() throws USBtinException {
        can.anfragen(HEIZMODUL, ZAEHLER_HEIZMODUL);
        can.anfragen(WAERMEPUMPE, BETRIEBSWERTE_WAERMEPUMPE);
        can.anfragen(HEIZMODUL, BETRIEBSWERTE_HEIZMODUL);
        for (Rohwert rohwert : ROHWERTE) {
            can.anfragen(rohwert.knoten(), rohwert.index());
        }
    }

    /**
     * Requests the settings, every hour
     */
    public void anfragen3600() throws USBtinException {
        can.anfragen(HEIZMODUL, EINSTELLUNGEN_HEIZMODUL);
        can.anfragen(MANAGER, PROGRAMMSCHALTER);
        can.anfragen(MANAGER, SOFTWARE_NUMMER, SOFTWARE_VERSION);
        can.anfragen(WAERMEPUMPE, SOFTWARE_NUMMER, SOFTWARE_VERSION);
    }

    /**
     * Raw value of a value found by the bus scan, signed
     */
    public ValueContainer<Double> getRohwert(Rohwert rohwert) throws Exception {
        ElsterMessage msg = can.nachricht(rohwert.knoten(), rohwert.index());
        if (msg == null) {
            throw new Exception("NO_VALUES_RECEIVED");
        }
        return new ValueContainer<>((double) msg.getRawValue(), msg.getTimestamp());
    }

    /**
     * Software number and version of the manager, e.g. "390 Version 11", null if not received yet
     */
    public String getSoftwareManager() {
        return software(MANAGER);
    }

    /**
     * Software number and version of the outdoor unit, e.g. "446 Version 2", null if not received yet
     */
    public String getSoftwareWaermepumpe() {
        return software(WAERMEPUMPE);
    }

    private String software(int knoten) {
        ElsterMessage nummer = can.nachricht(knoten, SOFTWARE_NUMMER);
        ElsterMessage version = can.nachricht(knoten, SOFTWARE_VERSION);
        if (nummer == null || version == null) {
            return null;
        }
        return (nummer.getRawValue() & 0xffff) + " Version " + (version.getRawValue() & 0xffff);
    }

    /**
     * Time of the first received compressor speed above 0, null while the compressor stands still
     */
    public Instant getVerdichterLaeuftSeit() {
        return verdichterLaeuftSeit;
    }

    /**
     * Start of the current run as shown: like getVerdichterLaeuftSeit, but a defrost does not start a new run.
     * Null while the compressor stands still.
     */
    public Instant getLaufBeginn() {
        Instant seit = verdichterLaeuftSeit;
        if (seit == null) {
            return null;
        }
        Instant gespeichert = laufBeginnGespeichert;
        if (gespeichert != null && !gespeichert.isAfter(seit)) {
            return gespeichert;
        }
        return laufBeginn(seit, verdichterGestopptUm, letzteAbtauung, laufBeginnVorher);
    }

    /**
     * The run before continues if the stop was at most ABTAU_PAUSE long and a defrost was seen after it
     */
    static Instant laufBeginn(Instant seit, Instant gestopptUm, Instant abtauung, Instant vorher) {
        if (vorher != null && gestopptUm != null && abtauung != null && !abtauung.isBefore(gestopptUm)
                && Duration.between(gestopptUm, seit).compareTo(ABTAU_PAUSE) <= 0) {
            return vorher;
        }
        return seit;
    }

    /**
     * Start of the current run from stored values, defrosts included: walks back from the last run over the runs
     * before as long as a stop of at most ABTAU_PAUSE followed by a defrost lies between them
     *
     * @param drehzahl   stored compressor speed by time, sorted
     * @param abtauungen times with a stored defrost
     * @return null if the compressor does not run at the last value
     */
    static Instant laufBeginn(java.util.SortedMap<Instant, Double> drehzahl, List<Instant> abtauungen) {
        List<Instant[]> laeufe = new java.util.ArrayList<>();
        Instant start = null;
        Instant letzte = null;
        for (Map.Entry<Instant, Double> e : drehzahl.entrySet()) {
            if (e.getValue() > 0) {
                if (start == null) {
                    start = e.getKey();
                }
            } else if (start != null) {
                // start, end (first 0)
                laeufe.add(new Instant[]{start, e.getKey()});
                start = null;
            }
            letzte = e.getKey();
        }
        if (start == null) {
            return null;
        }
        Instant beginn = start;
        for (int i = laeufe.size() - 1; i >= 0; i--) {
            Instant gestoppt = laeufe.get(i)[1];
            Instant bis = beginn.plus(ABTAU_PAUSE);
            boolean abtauung = abtauungen.stream().anyMatch(t -> !t.isBefore(gestoppt) && !t.isAfter(bis));
            if (Duration.between(gestoppt, beginn).compareTo(ABTAU_PAUSE) > 0 || !abtauung) {
                break;
            }
            beginn = laeufe.get(i)[0];
        }
        return letzte == null ? null : beginn;
    }

    /**
     * Time of the last stop of the compressor, null if none was seen since the start of the service
     */
    public Instant getVerdichterGestopptUm() {
        return verdichterGestopptUm;
    }

    /**
     * Start and stop of the compressor from the stored values, after a start of the service: until then only the
     * times seen by this service are known, a run already going would count from the start of the service. Taken
     * only where the stored time is earlier than the one seen and fits the current state.
     *
     * @param laeuftSeit first stored speed above 0 of the current run, null if unknown or standing still
     * @param gestopptUm first stored speed 0 after the last run before now, null if unknown
     * @param laufBeginn start of the current run with defrosts included, null if unknown
     */
    public void vorgeschichte(Instant laeuftSeit, Instant gestopptUm, Instant laufBeginn) {
        if (verdichterLaeuftSeit != null && laufBeginn != null && laufBeginn.isBefore(verdichterLaeuftSeit)) {
            laufBeginnGespeichert = laufBeginn;
        }
        Instant seit = verdichterLaeuftSeit;
        if (seit != null && laeuftSeit != null && laeuftSeit.isBefore(seit)) {
            verdichterLaeuftSeit = laeuftSeit;
            seit = laeuftSeit;
        }
        if (verdichterGestopptUm == null && gestopptUm != null && (seit == null || !gestopptUm.isAfter(seit))) {
            verdichterGestopptUm = gestopptUm;
        }
    }

    /**
     * Updates the compressor start and the defrost from the latest values, every 20 s
     */
    public void aktualisieren() {
        updateVerdichterLaeuftSeit();
        updateAbtauung();
    }

    private ElsterMessage nachricht(short index) throws Exception {
        ElsterMessage msg = can.nachricht(index);
        if (msg == null) {
            throw new Exception("NO_VALUES_RECEIVED");
        }
        return msg;
    }

    public ValueContainer<Short> getBetriebstatus() {
        ElsterMessage betriebsstatus = can.nachricht(BETRIEBS_STATUS);
        if (betriebsstatus == null) {
            return new ValueContainer<>((short) 0, "NO_VALUE", Instant.MIN);
        }
        // Payload is formatted as decimal, so the bit field has to be taken from the raw value
        return new ValueContainer<>(betriebsstatus.getRawValue(),
                betriebsstatus.getValue(), betriebsstatus.getTimestamp());
    }


    private ValueContainer<Boolean> isBetriebsstatusSet(ElsterBetriebsstatus flag) throws Exception {
        ElsterMessage betriebsstatus = nachricht(BETRIEBS_STATUS);
        return new ValueContainer<>(
                (betriebsstatus.getRawValue() & flag.id) == flag.id,
                betriebsstatus.getTimestamp()
        );
    }

    public ValueContainer<Boolean> isVerdichterOn() throws Exception {
        return isBetriebsstatusSet(ElsterBetriebsstatus.verdichter_1);
    }

    public ValueContainer<Boolean> isPufferladepumpeOn() throws Exception {
        return isBetriebsstatusSet(ElsterBetriebsstatus.pufferladepumpe_1);
    }

    public ValueContainer<Boolean> isWarmwasserladepumpe() throws Exception {
        return isBetriebsstatusSet(ElsterBetriebsstatus.warmwasserladepumpe);
    }

    /**
     * Whether the manager has switched on the pump of the heating circuits behind the buffer (output Heizkreispumpe
     * 1). The operating panel showed two pumps as on while PUMPENSTATUS was 0x1100 (2026-12-19), and the bit stays
     * set at standstill as PUMPENZYKLEN is off: the pump runs through the heating season. Says what the manager
     * switches, not whether the pump turns.
     */
    public ValueContainer<Boolean> isHeizkreispumpeOn() throws Exception {
        ValueContainer<Double> roh = getRohwert(PUMPENSTATUS);
        return new ValueContainer<>(heizkreispumpe(roh.getValue().intValue()), roh.getTimestamp());
    }

    static boolean heizkreispumpe(int roh) {
        return (roh & HEIZKREISPUMPE_BIT) != 0;
    }

    public ValueContainer<Boolean> isDHC_1On() throws Exception {
        return isBetriebsstatusSet(ElsterBetriebsstatus.dhc_1);
    }

    public ValueContainer<Boolean> isDHC_2On() throws Exception {
        return isBetriebsstatusSet(ElsterBetriebsstatus.dhc_2);
    }

    public ValueContainer<Boolean> isEvuSperre() throws Exception {
        return isBetriebsstatusSet(ElsterBetriebsstatus.evu_sperre);
    }


    /**
     * Energy in MWh, the sum counters do not contain the values of the current day. The value never falls: at midnight
     * the heat pump adds only the whole kWh of the day to the sum counter and drops the remaining Wh (e.g. 2026-09-23
     * 111.938458 -> 111.938 MWh), during the defrost the heat counter falls by a few Wh. The highest value is kept
     * until the counters exceed it again, it is lost on a restart. Parts from different request cycles are not used,
     * a too high value would be kept.
     */
    private ValueContainer<Double> getEnergie(short sumMWH, short sumKWH, short tagKWH, short tagWH) throws Exception {
        ElsterMessage elsterMessageMWH = nachricht(sumMWH);
        ElsterMessage elsterMessageKWH = nachricht(sumKWH);
        ElsterMessage elsterMessageTagKWH = nachricht(tagKWH);
        ElsterMessage elsterMessageTagWH = nachricht(tagWH);

        List<Instant> zeiten = Arrays.asList(elsterMessageKWH.getTimestamp(), elsterMessageMWH.getTimestamp(),
                elsterMessageTagKWH.getTimestamp(), elsterMessageTagWH.getTimestamp());
        if (!gleichzeitig(zeiten)) {
            throw new Exception("ZAEHLER_UNVOLLSTAENDIG");
        }

        Integer summeMWH =  Integer.parseInt(elsterMessageMWH.getValue());
        Integer summeKWH =  Integer.parseInt(elsterMessageKWH.getValue());
        Integer tagesKWH =  Integer.parseInt(elsterMessageTagKWH.getValue());
        Integer tagesWH =  Integer.parseInt(elsterMessageTagWH.getValue());

        double summe = hoechsteEnergie.merge(sumMWH, energie(summeMWH, summeKWH, tagesKWH, tagesWH), Math::max);

        return new ValueContainer<>(summe, Collections.min(zeiten));
    }

    static boolean gleichzeitig(List<Instant> zeiten) {
        return Duration.between(Collections.min(zeiten), Collections.max(zeiten)).compareTo(ZAEHLER_GLEICHZEITIG) <= 0;
    }

    static double energie(int summeMWH, int summeKWH, int tagesKWH, int tagesWH) {
        return summeMWH + (summeKWH/1000d) + (tagesKWH/1000d) + (tagesWH/(1000d*1000d));
    }

    public ValueContainer<Double> getAufnahmeLeistung() throws Exception {
        return getEnergie(EL_AUFNAHMELEISTUNG_HEIZ_SUM_MWH, EL_AUFNAHMELEISTUNG_HEIZ_SUM_KWH,
                EL_AUFNAHMELEISTUNG_HEIZ_TAG_KWH, EL_AUFNAHMELEISTUNG_HEIZ_TAG_WH);
    }

    public ValueContainer<Double> getAbgabeWaerme() throws Exception {
        return getEnergie(WAERMEERTRAG_HEIZ_SUM_MWH, WAERMEERTRAG_HEIZ_SUM_KWH,
                WAERMEERTRAG_HEIZ_TAG_KWH, WAERMEERTRAG_HEIZ_TAG_WH);
    }

    public ValueContainer<Double> getWaermeZusatzheizung() throws Exception {
        return getEnergie(WAERMEERTRAG_2WE_HEIZ_SUM_MWH, WAERMEERTRAG_2WE_HEIZ_SUM_KWH,
                WAERMEERTRAG_2WE_HEIZ_TAG_KWH, WAERMEERTRAG_2WE_HEIZ_TAG_WH);
    }


    /**
     * Efficiency with the electric counter corrected, it counts about 20 % too little
     */
    public ValueContainer<Double> getEffizienzKorrigiert() throws Exception {
        ValueContainer<Double> abgabeWaerme = getAbgabeWaerme();
        ValueContainer<Double> aufnahmeLeistung = getAufnahmeLeistung();
        return new ValueContainer<>(abgabeWaerme.getValue() / (aufnahmeLeistung.getValue() * STROMZAEHLER_KORREKTUR),
                Collections.min(Arrays.asList(abgabeWaerme.getTimestamp(), aufnahmeLeistung.getTimestamp())));
    }

    public ValueContainer<Double> getEffizienz() throws Exception {
        ValueContainer<Double> abgabeWaerme = getAbgabeWaerme();
        ValueContainer<Double> aufnahmeLeistung = getAufnahmeLeistung();
        return new ValueContainer<>(abgabeWaerme.getValue() / aufnahmeLeistung.getValue(),
                Collections.min(Arrays.asList(abgabeWaerme.getTimestamp(), aufnahmeLeistung.getTimestamp())));
    }

    public ValueContainer<Double> getDecimalValue(short index) throws Exception {
        ElsterMessage msg = nachricht(index);

        Double value = Double.parseDouble(msg.getValue().replace(",", "."));

        return new ValueContainer<>(value, msg.getTimestamp());
    }

    public ValueContainer<Double> getStromInverter() throws Exception {
        return getDecimalValue(TEST_OBJEKT_113_STROM_INVERTER);
    }

    public ValueContainer<Double> getVorlaufIstTemp() throws Exception {
        return getDecimalValue(WPVORLAUFIST);
    }

    public ValueContainer<Double> getRuecklaufIstTemp() throws Exception {
        return getDecimalValue(RUECKLAUFISTTEMP);
    }

    public ValueContainer<Double> getSpannungInverter() throws Exception {
        return getDecimalValue(TEST_OBJEKT_112_SPANNUNG_INVERTER);
    }

    public ValueContainer<Double> getLeistungInverter() throws Exception {
        ValueContainer<Double> spannungInverter = getSpannungInverter();
        ValueContainer<Double> stromInverter = getStromInverter();
        return new ValueContainer<>(spannungInverter.getValue() * stromInverter.getValue(),
                Collections.min(Arrays.asList(spannungInverter.getTimestamp(), stromInverter.getTimestamp())));
    }

    public ValueContainer<Double> getSpreizung() throws Exception {
        ValueContainer<Double> vorlauf = getVorlaufIstTemp();
        ValueContainer<Double> ruecklauf = getRuecklaufIstTemp();
        return new ValueContainer<>(vorlauf.getValue() - ruecklauf.getValue(),
                Collections.min(Arrays.asList(vorlauf.getTimestamp(), ruecklauf.getTimestamp())));
    }

    public ValueContainer<Double> getHeizungsdruck() throws Exception {
        return getDecimalValue(ANZEIGE_HEIZUNGSDRUCK);
    }

    public ValueContainer<Double> getLaufzeit_DHC1() throws Exception {
        return getDecimalValue(LAUFZEIT_DHC1);
    }

    public ValueContainer<Double> getLaufzeit_DHC2() throws Exception {
        return getDecimalValue(LAUFZEIT_DHC2);
    }

    public ValueContainer<Double> getLaufzeit_DHC12() throws Exception {
        return getDecimalValue(LAUFZEIT_DHC12);
    }

    public ValueContainer<Double> getHochdruck() throws Exception {
        return getDecimalValue(ANZEIGE_HOCHDRUCK);
    }

    public ValueContainer<Double> getNiederdruck() throws Exception {
        return getDecimalValue(ANZEIGE_NIEDERDRUCK);
    }

    /**
     * Outdoor temperature of the manager in 0.1 K, after which it computes the heating curve; 0x180 broadcasts it
     * every 5 s. Read along, only with can.logall.
     */
    public ValueContainer<Double> getAussentempWpm() throws KeinMesswert {
        return mitgelesenerWert(AUSSENTEMP, 10);
    }

    /**
     * Return temperature at the manager in 0.1 K, 0x180 answers the control unit every 10 s. Read along, only with
     * can.logall.
     */
    public ValueContainer<Double> getRuecklaufWpm() throws KeinMesswert {
        return mitgelesenerWert(RUECKLAUFISTTEMP, 10);
    }

    public ValueContainer<Double> getAussentemp() throws Exception {
        return getDecimalValue(AUSSENTEMP);
    }

    public ValueContainer<Double> getHeissgasTemp() throws Exception {
        return getDecimalValue(HEISSGAS_TEMP);
    }

    /**
     * Auxiliary boiler setpoint the heating controller 0x180 writes to the heat pump every 10 s (HILFSKESSELSOLL).
     * It follows the heating curve but is not the flow setpoint the heat pump controls to: that was about 33 degC on
     * 2026-11-16 while this was 26.5 degC. Kept under its first name VorlaufSoll in InfluxDB.
     */
    public ValueContainer<Double> getVorlaufSoll() throws Exception {
        return getScaledValue(HILFSKESSELSOLL, 10);
    }

    /**
     * Demand the manager writes to the heat pump every 10 s (SPEICHERBEDARF): 0 at standstill, 512 while heating on
     * 2026-11-15, the meaning of other values is unknown. The heat pump does not answer a request for it, so it is
     * read along on the bus, only with can.logall.
     */
    public ValueContainer<Double> getAnforderung() throws Exception {
        return mitgelesenerWert(SPEICHERBEDARF, 1);
    }

    /**
     * Value read along on the bus, only with can.logall
     *
     * @throws KeinMesswert without a current value: expected without can.logall, no warning every 20 s
     */
    public ValueContainer<Double> mitgelesenerWert(short index, double divisor) throws KeinMesswert {
        ElsterMessage msg = can.mitgelesen(index);
        if (!mitgelesen(msg == null ? null : msg.getTimestamp(), Instant.now())) {
            throw new KeinMesswert("NUR_MIT_ALLEN_NACHRICHTEN");
        }
        return new ValueContainer<>(msg.getRawValue() / divisor, msg.getTimestamp());
    }

    /**
     * Flow temperature in 0.1 K, 0x700 answers the manager every 5 s (0xFDF3). Matched the coarse flow of 0x514
     * within 1 K while heating on 2026-11-15, test until confirmed.
     */
    public ValueContainer<Double> getVorlaufFein() throws KeinMesswert {
        return mitgelesenerWert(FEIN_VORLAUF, 10);
    }

    /**
     * Return temperature in 0.1 K (0xFDF4), like getVorlaufFein
     */
    public ValueContainer<Double> getRuecklaufFein() throws KeinMesswert {
        return mitgelesenerWert(FEIN_RUECKLAUF, 10);
    }

    /**
     * Spread from the fine flow and return
     */
    public ValueContainer<Double> getSpreizungFein() throws KeinMesswert {
        ValueContainer<Double> vorlauf = getVorlaufFein();
        ValueContainer<Double> ruecklauf = getRuecklaufFein();
        return new ValueContainer<>(vorlauf.getValue() - ruecklauf.getValue(),
                Collections.min(Arrays.asList(vorlauf.getTimestamp(), ruecklauf.getTimestamp())));
    }

    /**
     * Third temperature of 0x700 in 0.1 K (0xFDF5), close to the fine flow, meaning unknown
     */
    public ValueContainer<Double> getFdf5() throws KeinMesswert {
        return mitgelesenerWert(FEIN_FDF5, 10);
    }

    /**
     * PWM the manager writes to 0x700 (0xFE1B), very likely the circulation pump: 100 at standstill, lower while
     * heating, the lower the more flow
     */
    public ValueContainer<Double> getPumpePwm() throws KeinMesswert {
        return mitgelesenerWert(PUMPE_PWM, 1);
    }

    /**
     * Frequency demanded from the compressor in Hz with two decimals, the heat pump answers the manager every 10 s
     * (0x0669 in 0.01 Hz). It follows the controller integral, also at standstill: about 34 Hz at -1000, 12 Hz at
     * +900. Above about 20 Hz the compressor runs at it, below it stays at its minimum of 20 Hz (2026-11-16).
     */
    public ValueContainer<Double> getFrequenzAnforderung() throws KeinMesswert {
        return mitgelesenerWert(FREQUENZ_ANFORDERUNG, 100);
    }

    /**
     * Controller integral the manager writes to the heat pump every 10 s (0x0917). It rises while the flow is above
     * the setpoint (about 34 degC, it follows the heating curve) and falls below. At -1000 the integral is reset to 0 and the compressor starts 40 to 60 s
     * later, briefly at 40 Hz, then it ramps up from about 26 Hz with the frequency demand; around +1000 it stops and the integral is
     * reset to 0 again (2026-11-16, 8 degC outside).
     */
    public ValueContainer<Double> getRegelIntegral() throws KeinMesswert {
        return mitgelesenerWert(REGEL_INTEGRAL, 1);
    }

    // The manager writes the demand every 10 s
    static final Duration MITGELESEN_MAX_ALTER = Duration.ofSeconds(60);

    /**
     * True if a value read along on the bus is current
     */
    static boolean mitgelesen(Instant zeit, Instant jetzt) {
        return zeit != null && !zeit.isBefore(jetzt.minus(MITGELESEN_MAX_ALTER));
    }

    /**
     * Value from the raw payload, for indices whose type in ElsterTable is unknown or wrong
     */
    private ValueContainer<Double> getScaledValue(short index, double divisor) throws Exception {
        ElsterMessage msg = nachricht(index);
        return new ValueContainer<>(msg.getRawValue() / divisor, msg.getTimestamp());
    }

    public ValueContainer<Double> getTaupunktReferenz() throws Exception {
        return getScaledValue(TAUPUNKT_REFERENZ, 10);
    }

    public ValueContainer<Double> getTaupunktKompensiert() throws Exception {
        return getScaledValue(TAUPUNKT_KOMPENSIERT, 10);
    }

    public ValueContainer<Double> getKondensationstemp() throws Exception {
        return getScaledValue(KONDENSATIONSTEMP, 10);
    }

    /**
     * How many K the compensated dew point may still fall before the heat pump defrosts; fails at standstill, in the
     * first 11 minutes after a start or a defrost and while the reference is learned again
     */
    public ValueContainer<Double> getAbtauReserve() throws Exception {
        if (!abtauReserveGueltig(verdichterLaeuftSeit, Instant.now())) {
            throw new KeinMesswert("COMPRESSOR_NOT_RUNNING_LONG_ENOUGH");
        }
        ValueContainer<Double> referenz = getTaupunktReferenz();
        ValueContainer<Double> kompensiert = getTaupunktKompensiert();
        Double reserve = abtauReserve(referenz.getValue(), kompensiert.getValue());
        if (reserve == null) {
            throw new KeinMesswert("REFERENCE_LEARNED");
        }
        Instant zeit = referenz.getTimestamp().isBefore(kompensiert.getTimestamp()) ? referenz.getTimestamp()
                : kompensiert.getTimestamp();
        return new ValueContainer<>(reserve, zeit);
    }

    /**
     * True if the compressor runs since at least ABTAU_RESERVE_AB; a defrost stops it for a moment and counts as a
     * new start
     */
    static boolean abtauReserveGueltig(Instant laeuftSeit, Instant jetzt) {
        return laeuftSeit != null && !laeuftSeit.plus(ABTAU_RESERVE_AB).isAfter(jetzt);
    }

    static Double abtauReserve(double referenz, double kompensiert) {
        if (referenz <= TAUPUNKT_WIRD_GELERNT) {
            return null;
        }
        return Math.round((kompensiert - referenz + ABTAU_SCHWELLE_K) * 10) / 10.0;
    }

    public ValueContainer<Double> getVerdichterDrehzahl() throws Exception {
        return getScaledValue(VERDICHTER_DREHZAHL, 1);
    }

    public ValueContainer<Double> getVerdichterEintrittstemp() throws Exception {
        return getScaledValue(VERDICHTER_EINTRITTSTEMP, 10);
    }

    public ValueContainer<Double> getVerdampferTemp() throws Exception {
        return getScaledValue(VERDAMPFERTEMP, 10);
    }

    public ValueContainer<Double> getOelsumpfTemp() throws Exception {
        return getScaledValue(OELSUMPFTEMP, 10);
    }

    public ValueContainer<Double> getVolumenstrom() throws Exception {
        return getScaledValue(WP_WASSERVOLUMENSTROM, 10);
    }

    public ValueContainer<Double> getLaufzeitVerdichterHeizen() throws Exception {
        return getScaledValue(LZ_VERDICHTER_HEIZEN, 1);
    }

    public ValueContainer<Double> getLaufzeitVerdichterAbtauen() throws Exception {
        return getScaledValue(LZ_VERDICHTER_ABTAUEN, 1);
    }

    public ValueContainer<Double> getDauerLetzteAbtauung() throws Exception {
        return getScaledValue(ZEIT_LETZTE_ABTAUUNG, 1);
    }

    public ValueContainer<Double> getVerdichterStarts() throws Exception {
        ValueContainer<Double> tausender = getScaledValue(VERDICHTER_STARTS_K, 1);
        ValueContainer<Double> rest = getScaledValue(VERDICHTER_STARTS, 1);
        return new ValueContainer<>(tausender.getValue() * 1000 + rest.getValue(),
                Collections.min(Arrays.asList(tausender.getTimestamp(), rest.getTimestamp())));
    }

    /**
     * Average compressor runtime per start in h since commissioning
     */
    public ValueContainer<Double> getLaufzeitProStart() throws Exception {
        ValueContainer<Double> laufzeit = getLaufzeitVerdichterHeizen();
        ValueContainer<Double> starts = getVerdichterStarts();
        if (starts.getValue() <= 0) {
            throw new Exception("KEINE_STARTS");
        }
        return new ValueContainer<>(laufzeit.getValue() / starts.getValue(),
                Collections.min(Arrays.asList(laufzeit.getTimestamp(), starts.getTimestamp())));
    }

    public ValueContainer<Double> getVerdichterSollDrehzahl() throws Exception {
        return getScaledValue(SOLLDREHZAHL_VERDICHTER, 1);
    }

    public ValueContainer<Double> getSollUeberhitzung() throws Exception {
        return getScaledValue(SOLL_UEBERHITZUNG, 10);
    }

    public ValueContainer<Double> getIstUeberhitzung() throws Exception {
        return getScaledValue(IST_UEBERHITZUNG, 10);
    }

    public ValueContainer<Double> getOeffnungsgradExv() throws Exception {
        return getScaledValue(OEFFNUNGSGRAD_EXV, 10);
    }

    public ValueContainer<Double> getLuefterIstDrehzahl() throws Exception {
        return getScaledValue(ISTDREHZAHL_LUEFTER, 1);
    }

    public ValueContainer<Double> getLuefterSollDrehzahl() throws Exception {
        return getScaledValue(SOLLDREHZAHL_LUEFTER, 1);
    }

    public ValueContainer<Double> getLuefterLeistung() throws Exception {
        return getScaledValue(LUEFTERLEISTUNG_REL, 1);
    }

    public ValueContainer<Double> getUmgebungstempInverter() throws Exception {
        return getScaledValue(UMGEBUNGSTEMPERATUR_INVERTER, 10);
    }

    public ValueContainer<Double> getTempInverterVerdichter() throws Exception {
        return getScaledValue(TEMPERATUR_INV_VERDICHTER, 10);
    }

    public ValueContainer<Double> getAuslegungstemperatur() throws Exception {
        return getScaledValue(AUSLEGUNGSTEMPERATUR, 10);
    }

    public ValueContainer<Double> getWaermebedarf() throws Exception {
        return getScaledValue(WAERMEBEDARF, 10);
    }

    public ValueContainer<Double> getSollSpreizung() throws Exception {
        return getScaledValue(SOLLSPREIZUNG, 10);
    }

    public ValueContainer<Double> getBivalenztemperatur() throws Exception {
        return getScaledValue(BIVALENZTEMPERATUR_HZG, 10);
    }

    public ValueContainer<Double> getEinsatzgrenzeHeizen() throws Exception {
        return getScaledValue(EINSATZGRENZE_HZG, 10);
    }

    public ValueContainer<Double> getSilentLeistung() throws Exception {
        return getScaledValue(SILENT_LEISTUNG, 1);
    }

    public ValueContainer<Double> getSilentLuefter() throws Exception {
        return getScaledValue(SILENT_LUEFTER, 1);
    }

    /**
     * Setting of the heat pump manager, stored hourly as WP_Einstellung_name; a change is reported by mail
     */
    public record Einstellung(String name, String label, String unit, int decimals,
                              Callable<ValueContainer<Double>> wert, String info, DoubleFunction<String> anzeige) {

        public Einstellung(String name, String label, String unit, int decimals, Callable<ValueContainer<Double>> wert,
                           String info) {
            this(name, label, unit, decimals, wert, info, null);
        }

        /**
         * Value as shown on the status page and in the mail, e.g. "Programmbetrieb"
         */
        public String text(double wert) {
            return anzeige != null ? anzeige.apply(wert)
                    : String.format(Locale.GERMANY, "%." + decimals + "f", wert) + (unit.isEmpty() ? "" : " " + unit);
        }
    }

    // Operating modes of the program switch as in the Elster tables; 2 checked on the display (2026-10-08)
    private static final Map<Integer, String> BETRIEBSARTEN = Map.of(
            0, "Notbetrieb", 1, "Bereitschaft", 2, "Programmbetrieb", 3, "Komfortbetrieb", 4, "Eco-Betrieb",
            5, "Warmwasserbetrieb");

    /**
     * Time slot of a heating program, high byte start and low byte end in quarters of an hour, e.g. 0x185a =
     * "06:00–22:30"; a byte above 96 means no slot
     */
    static String heizprogramm(double wert) {
        int roh = (int) wert & 0xffff;
        int start = roh >> 8;
        int ende = roh & 0xff;
        if (start > 96 || ende > 96) {
            return "kein Zeitraum";
        }
        return String.format("%02d:%02d–%02d:%02d", start / 4, start % 4 * 15, ende / 4, ende % 4 * 15);
    }

    static String betriebsart(double wert) {
        return BETRIEBSARTEN.getOrDefault((int) wert, "Betriebsart " + (int) wert);
    }

    private static final String WPM = " Einstellung im Wärmepumpenmanager.";

    /**
     * All settings in the order of the status page; the first ones limit the power, the others decide how often the
     * compressor starts
     */
    public List<Einstellung> getEinstellungen() {
        return List.of(
                new Einstellung("Betriebsart", "Betriebsart", "", 0, this::getBetriebsart,
                        "Programmschalter des Wärmepumpenmanagers (0x180). Programmbetrieb: Komfort-Temperatur in den "
                                + "Zeiten des Heizprogramms, sonst Eco. Komfortbetrieb: immer Komfort-Temperatur, "
                                + "bei Fußbodenheizung meist günstiger (keine Leistungsspitze am Morgen).",
                        Waermepumpe::betriebsart),
                new Einstellung("Auslegungstemperatur", "Auslegungstemperatur", "°C", 1, this::getAuslegungstemperatur,
                        "Tiefste Außentemperatur, für die die Anlage ausgelegt ist. Standard −15 °C." + WPM),
                new Einstellung("Waermebedarf", "Wärmebedarf", "kW", 1, this::getWaermebedarf,
                        "Heizlast des Hauses bei der Auslegungstemperatur. Daraus rechnet der Wärmepumpenmanager bei "
                                + "jeder Außentemperatur, wie weit der Verdichter höchstens hochregelt. Zu hoch "
                                + "eingestellt fährt er nach jedem Start weit über den Bedarf und taktet, zu niedrig "
                                + "reicht die Leistung bei Kälte nicht. Standard 15 kW." + WPM),
                new Einstellung("SollSpreizung", "Soll-Spreizung", "K", 1, this::getSollSpreizung,
                        "Gewünschter Unterschied zwischen Vor- und Rücklauf." + WPM),
                new Einstellung("Bivalenztemperatur", "Bivalenztemperatur", "°C", 1, this::getBivalenztemperatur,
                        "Unterhalb dieser Außentemperatur darf der Heizstab zuheizen. Standard −20 °C." + WPM),
                new Einstellung("EinsatzgrenzeHeizen", "Einsatzgrenze Heizen", "°C", 1, this::getEinsatzgrenzeHeizen,
                        "Unterhalb dieser Außentemperatur heizt nur noch der Heizstab. Standard −20 °C." + WPM),
                new Einstellung("SilentLeistung", "Silent Leistung", "%", 0, this::getSilentLeistung,
                        "Begrenzung der Verdichterleistung im leisen Silent-Betrieb, wirkt nur in den Zeiten von "
                                + "PROGRAMME → SILENTPROGRAMM 1. 70 % ist die Voreinstellung beim Aktivieren."
                                + (anlage == null ? "" : anlage.silent()) + WPM),
                new Einstellung("SilentLuefter", "Silent Lüfter", "%", 0, this::getSilentLuefter,
                        "Begrenzung der Lüfterdrehzahl im leisen Silent-Betrieb, wirkt nur in den Zeiten von "
                                + "PROGRAMME → SILENTPROGRAMM 1." + WPM),
                new Einstellung("Komforttemperatur", "Komfort-Temperatur", "°C", 1,
                        () -> getScaledValue(RAUMSOLLTEMP_I, 10), "Raum-Solltemperatur im Komfortbetrieb, Richtwert 20 °C. Ist es in der Übergangszeit zu "
                                + "kühl, laut Anleitung anheben; ohne Fernbedienung verschiebt das die Heizkurve." + WPM),
                new Einstellung("Ecotemperatur", "Eco-Temperatur", "°C", 1,
                        () -> getScaledValue(RAUMSOLLTEMP_NACHT, 10), "Raum-Solltemperatur im Eco-Betrieb. Standard 20 °C." + WPM),
                new Einstellung("Heizkurve", "Steigung Heizkurve", "", 2, () -> getScaledValue(HEIZKURVE, 100),
                        "Wie stark die Vorlauftemperatur mit sinkender Außentemperatur steigt. Eine steilere Kurve "
                                + "heizt mehr, der Verdichter läuft öfter. Richtwert WPL ACS bei Fußbodenheizung 0,4, "
                                + "bei Radiatoren 0,8 (WPM-3-Standard 0,6)." + WPM),
                new Einstellung("Kurvenabstand", "Abstand Heizkurve", "", 0,
                        () -> getScaledValue(HZK_KURVENABSTAND, 10),
                        "Abstand der Heizkurve, 1 bis 10, Standard 3 (Anleitung WPM 3)." + WPM),
                new Einstellung("Raumeinfluss", "Raumeinfluss", "", 0, this::getRaumeinfluss,
                        "Wie stark die Raumtemperatur an der Fernbedienung die Vorlauftemperatur verändert, aus bis "
                                + "20, Standard 5 (Anleitung WPM 3)." + WPM),
                new Einstellung("Stillstandzeit", "Stillstandzeit", "min", 0, () -> getScaledValue(SPERRZEIT, 1),
                        "Mindestpause zwischen zwei Verdichterstarts. Standard 20 min." + WPM),
                new Einstellung("Mindestlaufzeit", "Mindestlaufzeit", "min", 0,
                        () -> getScaledValue(MINDESTLAUFZEIT_WE, 1), "Mindestlaufzeit des Verdichters. Standard 10 min." + WPM),
                new Einstellung("Reglerdynamik", "Reglerdynamik", "", 0, this::getReglerdynamik,
                        "Schaltabstand zwischen Verdichter und den Stufen des Heizstabs, 1 bis 500. Richtwert WPL ACS "
                                + "bei Fußbodenheizung 25, bei Radiatoren 50 (ältere Anleitung: 10; WPM-3-Standard "
                                + "100)." + WPM),
                new Einstellung("HeizprogrammMoFr", "Heizprogramm Mo–Fr", "", 0,
                        () -> getScaledValue(HEIZPROG_1_MO_FR, 1),
                        "Zeitraum von HEIZPROGRAMM 1 an Werktagen (0x1480). Im Programmbetrieb gilt darin die "
                                + "Komfort-Temperatur, sonst die Eco-Temperatur." + WPM, Waermepumpe::heizprogramm),
                new Einstellung("HeizprogrammSaSo", "Heizprogramm Sa–So", "", 0,
                        () -> getScaledValue(HEIZPROG_1_SA_SO, 1),
                        "Zeitraum von HEIZPROGRAMM 1 am Wochenende (0x1490)." + WPM, Waermepumpe::heizprogramm),
                new Einstellung("SommerWinter", "Sommer/Winter-Umschaltung", "°C", 1,
                        () -> getScaledValue(SW_AUSSENTEMP, 10),
                        "Liegt die Außentemperatur darüber, heizt die Anlage nicht (Sommerbetrieb, 0x01BF)." + WPM),
                new Einstellung("Frostschutz", "Frostschutz Außentemperatur", "°C", 1,
                        () -> getScaledValue(AUSSEN_FROSTTEMP, 10),
                        "Darunter schützt die Anlage den Heizkreis vor Frost, auch außerhalb der Heizzeiten (0x0A00)."
                                + WPM),
                new Einstellung("MaxHeiztemperatur", "Maximale Heiztemperatur", "°C", 1,
                        () -> getScaledValue(MAX_HEIZUNG_TEMP, 10),
                        "Höchste Vorlauftemperatur im Heizbetrieb (0x01E8)." + WPM));
    }

    private ValueContainer<Double> getBetriebsart() throws Exception {
        ElsterMessage msg = nachricht(PROGRAMMSCHALTER);
        return new ValueContainer<>((double) littleEndian(msg.getRawValue()), msg.getTimestamp());
    }

    private ValueContainer<Double> getRaumeinfluss() throws Exception {
        ElsterMessage msg = nachricht(RAUMEINFLUSS);
        return new ValueContainer<>((double) littleEndian(msg.getRawValue()), msg.getTimestamp());
    }

    private ValueContainer<Double> getReglerdynamik() throws Exception {
        ElsterMessage msg = nachricht(SCHALTWERKDYNAMIKZEIT);
        return new ValueContainer<>((double) littleEndian(msg.getRawValue()), msg.getTimestamp());
    }

    /**
     * Value of an index with swapped bytes, e.g. 0x1900 = 25
     */
    static int littleEndian(short roh) {
        int wert = roh & 0xffff;
        return ((wert & 0xff) << 8) | (wert >> 8);
    }

    /**
     * Heat output calculated from flow rate and temperature difference
     */
    public ValueContainer<Double> getWaermeleistung() throws Exception {
        ValueContainer<Double> drehzahl = getVerdichterDrehzahl();
        if (drehzahl.getValue() <= 0) {
            return new ValueContainer<>(0d, drehzahl.getTimestamp());
        }
        if (!nachAnlauf(verdichterLaeuftSeit, Instant.now())) {
            throw new KeinMesswert("VERDICHTER_STARTET");
        }
        if (inAbtauung(letzteAbtauung, Instant.now())) {
            throw new KeinMesswert("ABTAUUNG");
        }
        ValueContainer<Double> volumenstrom = getVolumenstrom();
        // The flow rate is requested only every 60 s and can still be 0 from before the start; right after a defrost
        // the pump stands still for about a minute while the compressor runs. Both are expected, no warning.
        if (volumenstrom.getValue() <= 0) {
            throw new KeinMesswert("KEIN_VOLUMENSTROM");
        }
        ValueContainer<Double> spreizung = spreizungFuerWaerme();
        return new ValueContainer<>(waermeleistung(volumenstrom.getValue(), spreizung.getValue()),
                Collections.min(Arrays.asList(volumenstrom.getTimestamp(), spreizung.getTimestamp())));
    }

    /**
     * Spread for the heat output: from the fine flow and return if they are read along, else from the coarse ones.
     * Over 87 hours of steady run (2026-12-05 to 12-19) flow rate times fine spread gave 99.6 % of the heat counter
     * of the heat pump, each hour within 0.6 %; the coarse spread, in steps of about 1.1 K, gave 91.4 %.
     */
    private ValueContainer<Double> spreizungFuerWaerme() throws Exception {
        try {
            return getSpreizungFein();
        } catch (KeinMesswert e) {
            return getSpreizung();
        }
    }

    /**
     * True if the compressor runs longer than the start phase
     */
    static boolean nachAnlauf(Instant laeuftSeit, Instant jetzt) {
        return laeuftSeit != null && !Duration.between(laeuftSeit, jetzt).minus(ANLAUFZEIT).isNegative();
    }

    /**
     * True if the values show a defrost: EXV (almost) fully open shortly after a stop, or the evaporator warmer than
     * the flow while the compressor runs
     *
     * @param stillstand standstill before the current run or up to now, null if unknown
     */
    static boolean abtauung(double exvProzent, double verdampferTemp, double vorlaufTemp, double drehzahlHz,
                            Duration stillstand) {
        boolean kurzGestoppt = stillstand != null && stillstand.compareTo(ABTAUUNG_MAX_STILLSTAND) <= 0;
        return (exvProzent >= ABTAUUNG_EXV_PROZENT && kurzGestoppt)
                || (drehzahlHz > 0 && verdampferTemp > vorlaufTemp + ABTAUUNG_VERDAMPFER_UEBER_VORLAUF_K);
    }

    static Duration stillstand(Instant laeuftSeit, Instant gestopptUm, Instant jetzt) {
        if (gestopptUm == null) {
            return null;
        }
        return Duration.between(gestopptUm, laeuftSeit != null ? laeuftSeit : jetzt);
    }

    /**
     * True during the defrost and shortly after it
     */
    static boolean inAbtauung(Instant letzteAbtauung, Instant jetzt) {
        return letzteAbtauung != null && Duration.between(letzteAbtauung, jetzt).compareTo(ABTAUUNG_NACHLAUF) < 0;
    }

    /**
     * Remembers the last defrost, from the latest received values
     */
    private void updateAbtauung() {
        try {
            if (abtauung(getOeffnungsgradExv().getValue(), getVerdampferTemp().getValue(),
                    getVorlaufIstTemp().getValue(), getVerdichterDrehzahl().getValue(),
                    stillstand(verdichterLaeuftSeit, verdichterGestopptUm, Instant.now()))) {
                letzteAbtauung = Instant.now();
            }
        } catch (Exception e) {
            // values missing, no decision possible
        }
    }

    public ValueContainer<Boolean> isAbtauung() throws Exception {
        ValueContainer<Double> exv = getOeffnungsgradExv();
        return new ValueContainer<>(inAbtauung(letzteAbtauung, Instant.now()), exv.getTimestamp());
    }

    public ValueContainer<Double> getAbtauung() throws Exception {
        ValueContainer<Boolean> abtauung = isAbtauung();
        return new ValueContainer<>(abtauung.getValue() ? 1d : 0d, abtauung.getTimestamp());
    }

    /**
     * Remembers when the compressor started, from the latest received speed
     */
    private void updateVerdichterLaeuftSeit() {
        try {
            ValueContainer<Double> drehzahl = getVerdichterDrehzahl();
            if (drehzahl.getValue() <= 0) {
                if (verdichterLaeuftSeit != null) {
                    laufBeginnVorher = getLaufBeginn();
                    laufBeginnGespeichert = null;
                    verdichterGestopptUm = drehzahl.getTimestamp();
                }
                verdichterLaeuftSeit = null;
            } else if (verdichterLaeuftSeit == null) {
                verdichterLaeuftSeit = drehzahl.getTimestamp();
            }
        } catch (Exception e) {
            verdichterLaeuftSeit = null;
        }
    }

    /**
     * Heat output in kW from flow rate in l/min and temperature difference in K
     */
    static double waermeleistung(double volumenstromLproMin, double spreizungK) {
        return volumenstromLproMin / 60d * WAERMEKAPAZITAET_WASSER * spreizungK;
    }

    /**
     * The same line as wirkleistung as a Flux map step: turns each stored apparent power of the inverter into the
     * estimated real power in W, 0 while the compressor stands (up to laeuftAbW)
     */
    public static String wirkleistungFlux(double laeuftAbW) {
        return String.format(Locale.ROOT, """
                map(fn: (r) => {
                      anteil = if r._value <= %.1f then 0.0 else %.4f - %.1f / r._value
                      begrenzt = if r._value <= %.1f then 0.0 else if anteil < %.4f then %.4f else if anteil > %.4f then %.4f else anteil
                      return {r with _value: r._value * begrenzt}
                    })""", laeuftAbW, WIRKLEISTUNG_STEIGUNG, WIRKLEISTUNG_OFFSET_W, laeuftAbW,
                WIRKLEISTUNGSANTEIL_MIN, WIRKLEISTUNGSANTEIL_MIN, WIRKLEISTUNGSANTEIL_MAX, WIRKLEISTUNGSANTEIL_MAX);
    }

    /**
     * Estimated real power in W from the apparent power of the inverter in VA
     */
    static double wirkleistung(double scheinleistungVA) {
        if (scheinleistungVA <= 0) {
            return 0;
        }
        double anteil = WIRKLEISTUNG_STEIGUNG - WIRKLEISTUNG_OFFSET_W / scheinleistungVA;
        anteil = Math.max(WIRKLEISTUNGSANTEIL_MIN, Math.min(WIRKLEISTUNGSANTEIL_MAX, anteil));
        return scheinleistungVA * anteil;
    }

    /**
     * Estimated efficiency, calculated heat output divided by the estimated real power of the inverter
     */
    public ValueContainer<Double> getArbeitszahl() throws Exception {
        if (!nachAnlauf(verdichterLaeuftSeit, Instant.now())) {
            throw new KeinMesswert("VERDICHTER_AUS");
        }
        ValueContainer<Double> waermeleistung = getWaermeleistung();
        ValueContainer<Double> scheinleistung = getLeistungInverter();
        double wirkleistung = wirkleistung(scheinleistung.getValue());
        if (wirkleistung <= 0) {
            throw new KeinMesswert("VERDICHTER_AUS");
        }
        return new ValueContainer<>(waermeleistung.getValue() * 1000d / wirkleistung,
                Collections.min(Arrays.asList(waermeleistung.getTimestamp(), scheinleistung.getTimestamp())));
    }

    static final String FORMEL_SCHEINLEISTUNG = "Spannung × Strom des Inverters, ohne Leistungsfaktor";

    /**
     * Number for the formulas on the status page, e.g. 4,19 or 0,7
     */
    static String zahl(double value) {
        return new DecimalFormat("0.0#", DecimalFormatSymbols.getInstance(Locale.GERMANY)).format(value);
    }

    static String formelWaermeleistung() {
        return "Volumenstrom [l/min] ÷ 60 × " + zahl(WAERMEKAPAZITAET_WASSER) + " kJ/(kg·K) × Spreizung [K], "
                + "die Spreizung aus dem feinen Vor- und Rücklauf, ohne sie aus den groben Werten. "
                + "0 bei stehendem Verdichter, kein Wert in den ersten " + ANLAUFZEIT.toSeconds()
                + " s nach dem Start, während der Abtauung und ohne Volumenstrom";
    }

    static String formelArbeitszahl() {
        return "Wärmeleistung ÷ Wirkleistung, Wirkleistung = Scheinleistung × (" + zahl(WIRKLEISTUNG_STEIGUNG)
                + " − " + (int) WIRKLEISTUNG_OFFSET_W + " W ÷ Scheinleistung), Anteil begrenzt auf "
                + zahl(WIRKLEISTUNGSANTEIL_MIN) + " bis " + zahl(WIRKLEISTUNGSANTEIL_MAX)
                + " (ermittelt durch Abgleich mit einem Hauszähler an einer WPL 17 ACS classic)";
    }

    static String formelAbtauung() {
        return "An, wenn das Expansionsventil innerhalb von " + ABTAUUNG_MAX_STILLSTAND.toMinutes()
                + " min nach einem Verdichterstopp auf mindestens " + (int) ABTAUUNG_EXV_PROZENT
                + " % öffnet oder der Verdampfer bei laufendem Verdichter mehr als "
                + (int) ABTAUUNG_VERDAMPFER_UEBER_VORLAUF_K + " K wärmer als der Vorlauf ist. Bleibt "
                + ABTAUUNG_NACHLAUF.toSeconds() + " s nach dem Ende an";
    }
}
