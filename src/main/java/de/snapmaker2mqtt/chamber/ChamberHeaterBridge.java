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
import org.json.JSONObject;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Couples one Panda Breath with its printer and publishes the result. Read only: the device's own
 * topics are only listened to, nothing is sent to it.
 *
 * <p>The Panda Breath (firmware 1.0.4+, bound to the broker on its "Bind a Broker" page) publishes
 * {@code panda_breath/<device id>/state} and {@code .../availability}. The bridge combines that
 * with the state of the printer from config.yml and publishes:
 * <pre>
 * &lt;base&gt;/&lt;heater&gt;/availability     online / offline of the Panda Breath (retained)
 * &lt;base&gt;/&lt;heater&gt;/state            state as JSON, incl. whether it is active for its printer
 * &lt;base&gt;/&lt;heater&gt;/event            activated / deactivated (not retained)
 * &lt;base&gt;/&lt;heater&gt;/event/&lt;type&gt;     the same, one topic per event type
 * &lt;base&gt;/&lt;heater&gt;/event/last       the most recent event (retained)
 * </pre>
 * The heater counts as active for its printer while it is switched on for heating (not drying
 * filament) and the printer prints or is paused.
 */
public class ChamberHeaterBridge implements SnapmakerListener {

    private static final Logger LOG = Logger.getLogger(ChamberHeaterBridge.class.getName());
    private static final long PUBLISH_INTERVAL_MS = 1000;

    private final ChamberHeaterSettings settings;
    private final SnapmakerPrinter printer;
    private final MqttManager mqtt;
    private final String topic;
    private final String deviceBase;
    private final ScheduledExecutorService worker;

    // only accessed on the worker thread
    private PandaBreathState device;
    private Boolean deviceOnline;
    private Instant deviceUpdate;
    private PrinterStatus printerStatus;
    private Boolean lastAvailable;
    private Boolean lastActive;
    private JSONObject pending;
    private JSONObject lastState;
    private String lastStateWithoutTime;
    private String lastEvent;

    public ChamberHeaterBridge(ChamberHeaterSettings settings, SnapmakerPrinter printer, MqttManager mqtt) {
        this.settings = settings;
        this.printer = printer;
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
        LOG.info("Starting chamber heater '" + settings.name() + "' (Panda Breath " + deviceBase
                + ", printer '" + settings.printer() + "')");
        printer.addListener(this);
        worker.scheduleWithFixedDelay(this::flush, PUBLISH_INTERVAL_MS, PUBLISH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        submit(() -> {
            printerStatus = printer.getStatus();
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
        printer.removeListener(this);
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
            printerStatus = status;
            update();
        });
    }

    private void onDeviceState(String payload) {
        PandaBreathState state = PandaBreathState.parse(payload);
        if (state == null) {
            LOG.fine(() -> "Chamber heater '" + settings.name() + "': ignoring state that is not JSON: " + payload);
            return;
        }
        device = state;
        deviceUpdate = Instant.now();
        update();
    }

    private void onDeviceAvailability(String payload) {
        deviceOnline = payload.trim().equalsIgnoreCase("online");
        update();
    }

    private void update() {
        // a device that sends state but no availability topic counts as online
        boolean available = device != null && !Boolean.FALSE.equals(deviceOnline);
        PrinterStatus p = printerStatus;
        boolean printing = p != null && p.online() && p.printState().isActive();
        boolean active = available && device.heatingMode() && printing;

        if (!Objects.equals(lastAvailable, available)) {
            lastAvailable = available;
            mqtt.publishRetained(topic + "/availability", available ? "online" : "offline");
            LOG.info("Chamber heater '" + settings.name() + "' is " + (available ? "online" : "offline"));
        }
        JSONObject state = state(available, active, p);
        if (lastActive != null && lastActive != active) {
            publishState(state);
            event(active ? "activated" : "deactivated", p);
        } else if (!withoutTime(state).equals(lastStateWithoutTime)) {
            pending = state;
        }
        lastActive = active;
    }

    private JSONObject state(boolean available, boolean active, PrinterStatus p) {
        JSONObject j = new JSONObject();
        j.put("available", available);
        j.put("lastUpdate", (deviceUpdate == null ? Instant.now() : deviceUpdate).toString());
        j.put("device", settings.device());
        j.put("printer", settings.printer());
        j.put("printerState", p == null ? "offline" : p.printState().key());
        j.put("active", active);
        j.put("activeFor", active ? settings.printer() : "");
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

    private void event(String type, PrinterStatus p) {
        JSONObject j = new JSONObject();
        j.put("event", type);
        j.put("heater", settings.name());
        j.put("printer", settings.printer());
        j.put("timestamp", Instant.now().toString());
        j.put("printerState", p == null ? "offline" : p.printState().key());
        if (p != null && p.printState().isActive()) {
            put(j, "filename", p.filename());
        }
        if (device != null) {
            put(j, "temperature", device.chamberTemperature());
            put(j, "mode", device.mode());
            if (type.equals("activated")) {
                put(j, "targetTemperature", device.targetTemperature());
            }
        }
        String json = j.toString();
        LOG.info("Chamber heater '" + settings.name() + "': " + type + " for printer '" + settings.printer() + "'");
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
