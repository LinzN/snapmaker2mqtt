/*
 * Copyright (c) 2026 MirraNET, Niklas Linz. All rights reserved.
 *
 * This file is part of the MirraNET project and is licensed under the
 * GNU Lesser General Public License v3.0 (LGPLv3).
 *
 * You may use, distribute and modify this code under the terms
 * of the LGPLv3 license. You should have received a copy of the
 * license along with this file. If not, see <https://www.gnu.org/licenses/lgpl-3.0.html>
 * or contact: niklas.linz@mirranet.de
 */


package de.snapmaker2mqtt.chamber;

import de.mirranet.snapmaker.PrinterStatus;
import de.mirranet.snapmaker.SnapmakerListener;
import de.mirranet.snapmaker.SnapmakerPrinter;
import de.snapmaker2mqtt.mqtt.MqttManager;
import de.snapmaker2mqtt.printer.PrinterBridge;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Couples one Panda Breath with its printer.
 *
 * <p>The Panda Breath (firmware 1.0.4+, bound to the broker on its "Bind a Broker" page) publishes
 * {@code panda_breath/<device id>/state} and {@code .../availability}. The bridge combines that
 * with the state of its printer and publishes:
 * <pre>
 * &lt;base&gt;/&lt;heater&gt;/availability     online / offline of the Panda Breath (retained)
 * &lt;base&gt;/&lt;heater&gt;/state            state as JSON, incl. whether it is active for its printer
 * &lt;base&gt;/&lt;heater&gt;/event            activated / deactivated (not retained)
 * &lt;base&gt;/&lt;heater&gt;/event/&lt;type&gt;     the same, one topic per event type
 * &lt;base&gt;/&lt;heater&gt;/event/last       the most recent event (retained)
 * </pre>
 * It also adds {@code chamberHeaterOn}, {@code chamberHeaterTemperature} and
 * {@code chamberHeaterTarget} to the state of the printer.
 *
 * <p>The printer is the one set in config.yml, or, if none is set, the configured printer whose
 * host matches the {@code printer_ip} the Panda Breath reports.
 *
 * <p>Read only: nothing is ever sent to the Panda Breath.
 *
 * <p>The device does not report whether its heater is running, so the bridge works it out:
 * switched on in always-on mode means heating; switched on in auto mode means heating while the
 * printer's bed target is at least the heater threshold (from {@code autoMode} in config.yml or the
 * device's own setting), like the device's own rule - preheating counts too. Drying filament never
 * counts. The heater is active for its printer while it heats in auto mode (then it heats because
 * of that printer), or in always-on mode while the printer prints or is paused.
 */
public class ChamberHeaterBridge implements SnapmakerListener {

    private static final Logger LOG = Logger.getLogger(ChamberHeaterBridge.class.getName());
    private static final long PUBLISH_INTERVAL_MS = 1000;

    private final ChamberHeaterSettings settings;
    private final ChamberHeaterSettings.AutoMode auto;
    /** All configured printers by name. */
    private final Map<String, PrinterBridge> printers;
    /** Printer name by host and by its resolved IP address. */
    private final Map<String, String> printerByAddress;
    private final MqttManager mqtt;
    private final String topic;
    private final String deviceBase;
    private final ScheduledExecutorService worker;

    // only accessed on the worker thread
    private PandaBreathState device;
    private Boolean deviceOnline;
    private Instant deviceUpdate;
    private PrinterStatus printerStatus;
    /** Name of the printer the heater currently belongs to, null while unknown. */
    private String printerName;
    private String reportedIp;
    private Boolean lastAvailable;
    private Boolean lastActive;
    /** Printer the heater was last active for, named in the deactivated event. */
    private String activePrinter;
    private JSONObject pending;
    private JSONObject lastState;
    private String lastStateWithoutTime;
    private String lastPrinterFields;
    private String lastEvent;

    /**
     * @param printers     all configured printers by name
     * @param printerHosts host of each printer from config.yml, by printer name
     */
    public ChamberHeaterBridge(ChamberHeaterSettings settings, Map<String, PrinterBridge> printers,
                               Map<String, String> printerHosts, MqttManager mqtt) {
        this.settings = settings;
        this.auto = settings.autoMode();
        this.printers = printers;
        this.printerByAddress = new HashMap<>();
        printerHosts.forEach((name, host) -> {
            printerByAddress.put(host, name);
            try {
                printerByAddress.putIfAbsent(InetAddress.getByName(host).getHostAddress(), name);
            } catch (UnknownHostException e) {
                // a host that does not resolve can still match by its literal name
            }
        });
        this.mqtt = mqtt;
        this.topic = mqtt.printerTopic(settings.name());
        this.deviceBase = settings.topicBase();
        this.worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "snapmaker2mqtt-" + settings.name());
            t.setDaemon(true);
            return t;
        });
    }

    public String getName() {
        return settings.name();
    }

    /** Subscribes before the broker connection is made, so retained device messages arrive at once. */
    public void subscribe() {
        mqtt.subscribeForeign(deviceBase + "/state", (t, payload, retained) -> submit(() -> onDeviceState(payload)));
        mqtt.subscribeForeign(deviceBase + "/availability", (t, payload, retained) -> submit(() -> onDeviceAvailability(payload)));
    }

    public void start() {
        LOG.info("Starting chamber heater '" + settings.name() + "' (Panda Breath " + deviceBase + ", printer "
                + (settings.printer() == null ? "found by its printer_ip" : "'" + settings.printer() + "'")
                + ", read only)");
        worker.scheduleWithFixedDelay(this::flush, PUBLISH_INTERVAL_MS, PUBLISH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        submit(() -> {
            if (settings.printer() != null) {
                couple(settings.printer(), null);
            }
            update();
        });
        // a device that never publishes is reported once, so a wrong device id is easy to spot
        worker.schedule(() -> {
            if (device == null && deviceOnline == null) {
                LOG.warning("Chamber heater '" + settings.name() + "': nothing received on " + deviceBase
                        + "/state yet - check 'device' in config.yml and that the Panda Breath is bound to this broker");
            }
        }, 30, TimeUnit.SECONDS);
    }

    public void stop() {
        printers.values().forEach(p -> p.getPrinter().removeListener(this));
        worker.shutdownNow();
        mqtt.publishRetained(topic + "/availability", "offline");
    }

    /** Re-publishes everything retained, e.g. after the broker connection came back. */
    public void republish() {
        submit(() -> {
            if (lastAvailable != null) {
                mqtt.publishRetained(topic + "/availability", lastAvailable ? "online" : "offline");
            }
            if (lastState != null) {
                mqtt.publishState(topic + "/state", lastState);
            }
            if (lastEvent != null) {
                mqtt.publishRetained(topic + "/event/last", lastEvent);
            }
        });
    }

    @Override
    public void onStatus(PrinterStatus status) {
        // printer's event thread: hand over and return
        submit(() -> {
            // a printer the heater was moved away from may still deliver one last status
            if (status.printerId().equals(printerName)) {
                printerStatus = status;
                update();
            }
        });
    }

    // ---- device messages

    private void onDeviceState(String payload) {
        PandaBreathState state = PandaBreathState.parse(payload);
        if (state == null) {
            LOG.fine(() -> "Chamber heater '" + settings.name() + "': ignoring state that is not JSON: " + payload);
            return;
        }
        device = state;
        deviceUpdate = Instant.now();
        resolvePrinter(state.boundPrinterIp());
        update();
    }

    private void onDeviceAvailability(String payload) {
        boolean online = payload.trim().equalsIgnoreCase("online");
        deviceOnline = online;
        update();
    }

    /** Finds the printer by the IP the Panda Breath reports, unless config.yml names one. */
    private void resolvePrinter(String ip) {
        String byIp = ip == null ? null : printerByAddress.get(ip);
        if (settings.printer() != null) {
            if (byIp != null && !byIp.equals(settings.printer()) && !ip.equals(reportedIp)) {
                reportedIp = ip;
                LOG.warning("Chamber heater '" + settings.name() + "': the Panda Breath is set up for " + ip
                        + " (printer '" + byIp + "'), but config.yml assigns it to '" + settings.printer() + "'");
            }
            return;
        }
        if (byIp == null && ip != null && !ip.equals(reportedIp)) {
            reportedIp = ip;
            LOG.warning("Chamber heater '" + settings.name() + "': the Panda Breath is set up for printer " + ip
                    + ", which is not a printer in config.yml - set 'printer' or fix the IP in the Panda Breath");
        }
        couple(byIp, ip);
    }

    private void couple(String name, String ip) {
        if (Objects.equals(name, printerName)) {
            return;
        }
        if (printerName != null) {
            PrinterBridge old = printers.get(printerName);
            old.getPrinter().removeListener(this);
            old.setChamberHeaterFields(null);
            lastPrinterFields = null;
        }
        printerName = name;
        printerStatus = null;
        if (name != null) {
            SnapmakerPrinter p = printers.get(name).getPrinter();
            p.addListener(this);
            printerStatus = p.getStatus();
            LOG.info("Chamber heater '" + settings.name() + "' belongs to printer '" + name + "'"
                    + (ip == null ? "" : " (found by its printer_ip " + ip + ")"));
        }
    }

    // ---- state, auto mode, events

    private void update() {
        // a device that sends state but no availability topic counts as online
        boolean available = device != null && !Boolean.FALSE.equals(deviceOnline);
        PrinterStatus p = printerStatus;
        boolean printing = p != null && p.online() && p.printState().isActive();

        boolean heating = available && heating(device, p);
        boolean active = heating && ("auto".equals(device.mode()) || printing);

        if (!Objects.equals(lastAvailable, available)) {
            lastAvailable = available;
            mqtt.publishRetained(topic + "/availability", available ? "online" : "offline");
            LOG.info("Chamber heater '" + settings.name() + "' is " + (available ? "online" : "offline"));
        }
        publishPrinterFields(available, heating);

        JSONObject state = state(available, active, heating, p);
        if (lastActive != null && lastActive != active) {
            publishState(state);
            if (active) {
                activePrinter = printerName;
            }
            event(active ? "activated" : "deactivated", activePrinter, p);
        } else if (!withoutTime(state).equals(lastStateWithoutTime)) {
            pending = state;
        }
        lastActive = active;
    }

    /**
     * Works out whether the heater runs: on, not drying filament, and either in always-on mode or
     * in auto mode with the printer's bed target at least the heater threshold.
     */
    private boolean heating(PandaBreathState d, PrinterStatus p) {
        if (!d.heatingMode()) {
            return false;
        }
        if (!"auto".equals(d.mode())) {
            return true;
        }
        Integer threshold = heaterThreshold();
        Double bedTarget = p == null ? null : p.bedTarget();
        return auto.enabled() && p != null && p.online() && threshold != null && bedTarget != null
                && bedTarget >= threshold;
    }

    /** Heater threshold of the auto mode: from config.yml, else the device's own setting. */
    private Integer heaterThreshold() {
        if (auto.heaterThreshold() != null) {
            return auto.heaterThreshold();
        }
        return device == null || device.heaterTriggerTemperature() == null ? null
                : (int) Math.round(device.heaterTriggerTemperature());
    }

    /** Chamber target while heating: from config.yml in auto mode, else the device's own setting. */
    private Double targetTemperature() {
        if ("auto".equals(device.mode()) && auto.targetTemperature() != null) {
            return auto.targetTemperature().doubleValue();
        }
        return device.targetTemperature();
    }

    /** Fields for the printer's state, e.g. for cost tracking. Only published on change. */
    private void publishPrinterFields(boolean available, boolean heating) {
        if (printerName == null) {
            return;
        }
        JSONObject f = new JSONObject();
        f.put("chamberHeaterOn", heating);
        if (available && device.chamberTemperature() != null) {
            f.put("chamberHeaterTemperature", device.chamberTemperature());
        }
        Double target = heating ? targetTemperature() : null;
        f.put("chamberHeaterTarget", target != null ? target : 0);
        String json = f.toString();
        if (!json.equals(lastPrinterFields)) {
            lastPrinterFields = json;
            printers.get(printerName).setChamberHeaterFields(f);
        }
    }

    private JSONObject state(boolean available, boolean active, boolean heating, PrinterStatus p) {
        JSONObject j = new JSONObject();
        j.put("available", available);
        j.put("lastUpdate", (deviceUpdate == null ? Instant.now() : deviceUpdate).toString());
        j.put("device", settings.device());
        j.put("printer", printerName == null ? "" : printerName);
        j.put("printerState", p == null ? "offline" : p.printState().key());
        j.put("active", active);
        j.put("activeFor", active ? printerName : "");
        j.put("heating", heating);
        j.put("autoMode", auto.enabled());
        if (auto.enabled() && heaterThreshold() != null) {
            j.put("autoHeaterThreshold", heaterThreshold());
        }
        if (p != null && p.bedTarget() != null) {
            j.put("printerBedTarget", p.bedTarget());
        }
        if (active && p.filename() != null) {
            j.put("filename", p.filename());
        }
        PandaBreathState d = device;
        if (d != null) {
            put(j, "temperature", d.chamberTemperature());
            put(j, "switchedOn", d.switchedOn());
            put(j, "mode", d.mode());
            put(j, "targetTemperature", d.targetTemperature());
            put(j, "filterTemperature", d.filterTemperature());
            put(j, "heaterTriggerTemperature", d.heaterTriggerTemperature());
            put(j, "dryingActive", d.dryingActive());
            put(j, "dryingTemperature", d.dryingTemperature());
            put(j, "dryingHours", d.dryingHours());
            put(j, "dryingRemaining", d.dryingRemainingMinutes());
            put(j, "boundPrinterName", d.boundPrinterName());
            put(j, "boundPrinterIp", d.boundPrinterIp());
        }
        return j;
    }

    private void event(String type, String eventPrinter, PrinterStatus p) {
        boolean samePrinter = p != null && eventPrinter != null && eventPrinter.equals(p.printerId());
        JSONObject j = new JSONObject();
        j.put("event", type);
        j.put("heater", settings.name());
        j.put("printer", eventPrinter == null ? "" : eventPrinter);
        j.put("timestamp", Instant.now().toString());
        j.put("printerState", samePrinter ? p.printState().key() : "offline");
        if (samePrinter && p.printState().isActive()) {
            put(j, "filename", p.filename());
        }
        if (device != null) {
            put(j, "temperature", device.chamberTemperature());
            put(j, "mode", device.mode());
            if (type.equals("activated")) {
                put(j, "targetTemperature", targetTemperature());
            }
        }
        String json = j.toString();
        LOG.info("Chamber heater '" + settings.name() + "': " + type + " for printer '" + eventPrinter + "'");
        mqtt.publish(topic + "/event", json, false);
        mqtt.publish(topic + "/event/" + type, json, false);
        mqtt.publishRetained(topic + "/event/last", json);
        lastEvent = json;
    }

    private void flush() {
        if (pending != null) {
            publishState(pending);
        }
    }

    private void publishState(JSONObject state) {
        pending = null;
        lastState = state;
        lastStateWithoutTime = withoutTime(state);
        mqtt.publishState(topic + "/state", state);
    }

    private static String withoutTime(JSONObject state) {
        JSONObject copy = new JSONObject(state.toString());
        copy.remove("lastUpdate");
        return copy.toString();
    }

    private static void put(JSONObject j, String key, Object value) {
        if (value != null) {
            j.put(key, value);
        }
    }

    private void submit(Runnable task) {
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            // shutting down
        }
    }
}
