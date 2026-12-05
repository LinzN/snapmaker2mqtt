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

import de.mirranet.snapmaker.ChamberHeaterStatus;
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
 * Publishes one chamber heater (Panda Breath) to MQTT, read from the Klipper of the printer it is
 * installed in. Read only: the heater is controlled by the printer (M141/M191 from the slicer).
 *
 * <pre>
 * &lt;base&gt;/&lt;heater&gt;/availability     online / offline (retained)
 * &lt;base&gt;/&lt;heater&gt;/state            state as JSON, incl. whether it is active for its printer
 * &lt;base&gt;/&lt;heater&gt;/event            activated / deactivated (not retained)
 * &lt;base&gt;/&lt;heater&gt;/event/&lt;type&gt;     the same, one topic per event type
 * &lt;base&gt;/&lt;heater&gt;/event/last       the most recent event (retained)
 * </pre>
 */
public class ChamberHeaterBridge implements SnapmakerListener {

    private static final Logger LOG = Logger.getLogger(ChamberHeaterBridge.class.getName());
    private static final long PUBLISH_INTERVAL_MS = 1000;

    private final ChamberHeaterSettings settings;
    private final SnapmakerPrinter printer;
    private final MqttManager mqtt;
    private final String topic;
    private final ScheduledExecutorService worker;

    // only accessed on the worker thread
    private Boolean lastAvailable;
    private Boolean lastActive;
    private String lastStateWithoutTime;
    private JSONObject pending;
    private JSONObject lastState;
    private String lastEvent;
    private boolean missingReported;

    public ChamberHeaterBridge(ChamberHeaterSettings settings, SnapmakerPrinter printer, MqttManager mqtt) {
        this.settings = settings;
        this.printer = printer;
        this.mqtt = mqtt;
        this.topic = mqtt.printerTopic(settings.name());
        this.worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "snapmaker2mqtt-" + settings.name());
            t.setDaemon(true);
            return t;
        });
    }

    public String getName() {
        return settings.name();
    }

    public void start() {
        LOG.info("Starting chamber heater '" + settings.name() + "' (heater_generic " + settings.klipperName()
                + " of printer '" + settings.printer() + "')");
        printer.addListener(this);
        worker.scheduleWithFixedDelay(this::flush, PUBLISH_INTERVAL_MS, PUBLISH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        submit(() -> update(printer.getStatus()));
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
        // runs on the printer's event thread: hand over and return
        submit(() -> update(status));
    }

    private void update(PrinterStatus status) {
        ChamberHeaterStatus heater = status.online() ? status.chamberHeaters().get(settings.klipperName()) : null;
        if (status.online() && heater == null && !missingReported) {
            missingReported = true;
            LOG.warning("Chamber heater '" + settings.name() + "': printer '" + settings.printer()
                    + "' has no [heater_generic " + settings.klipperName() + "] - enable the Panda Breath in the"
                    + " U1 Extended Firmware (Firmware Config) or check 'klipperName'");
        } else if (heater != null) {
            missingReported = false;
        }

        boolean available = heater != null && !Boolean.FALSE.equals(heater.deviceConnected());
        boolean active = available && heater.active();

        if (!Objects.equals(lastAvailable, available)) {
            lastAvailable = available;
            mqtt.publishRetained(topic + "/availability", available ? "online" : "offline");
            LOG.info("Chamber heater '" + settings.name() + "' is " + (available ? "online" : "offline"));
        }

        JSONObject state = state(status, heater, available, active);
        if (lastActive != null && lastActive != active) {
            // the state that goes with the event is published first
            publishState(state);
            event(active ? "activated" : "deactivated", status, heater);
        } else {
            String withoutTime = withoutTime(state);
            if (!withoutTime.equals(lastStateWithoutTime)) {
                pending = state;
            }
        }
        lastActive = active;
    }

    private JSONObject state(PrinterStatus status, ChamberHeaterStatus h, boolean available, boolean active) {
        JSONObject j = new JSONObject();
        j.put("available", available);
        j.put("lastUpdate", Instant.now().toString());
        j.put("printer", settings.printer());
        j.put("printerState", status.printState().key());
        j.put("active", active);
        j.put("activeFor", active ? settings.printer() : "");
        if (active && status.filename() != null && status.printState().isActive()) {
            j.put("filename", status.filename());
        }
        if (h != null) {
            put(j, "temperature", round(h.temperature()));
            put(j, "targetTemperature", round(h.target()));
            put(j, "power", h.power() == null ? null : round(h.power() * 100));
            put(j, "deviceConnected", h.deviceConnected());
            put(j, "heating", h.deviceHeating());
            put(j, "mode", h.workMode());
            put(j, "deviceTarget", round(h.deviceTarget()));
            put(j, "heaterTemperature", round(h.heaterTemperature()));
            put(j, "autoEnabled", h.autoEnabled());
            put(j, "autoTarget", round(h.autoTarget()));
            put(j, "dryingActive", h.dryingActive());
            put(j, "dryingRemaining", h.dryingRemainingMinutes());
        }
        return j;
    }

    private void event(String type, PrinterStatus status, ChamberHeaterStatus h) {
        JSONObject j = new JSONObject();
        j.put("event", type);
        j.put("heater", settings.name());
        j.put("printer", settings.printer());
        j.put("timestamp", Instant.now().toString());
        j.put("printerState", status.printState().key());
        put(j, "filename", status.printState().isActive() ? status.filename() : null);
        if (h != null) {
            put(j, "temperature", round(h.temperature()));
            if (type.equals("activated")) {
                Double target = h.target() != null && h.target() > 0 ? h.target() : h.autoTarget();
                put(j, "targetTemperature", round(target));
            }
        }
        String json = j.toString();
        LOG.info("Chamber heater '" + settings.name() + "': " + type + " for printer '" + settings.printer() + "'"
                + (j.has("targetTemperature") ? " (" + j.get("targetTemperature") + " °C)" : ""));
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

    private static Double round(Double value) {
        return value == null ? null : Math.round(value * 10.0) / 10.0;
    }

    private void submit(Runnable task) {
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            // shutting down
        }
    }
}
