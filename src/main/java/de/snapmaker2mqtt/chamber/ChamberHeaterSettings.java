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

import java.util.Map;

/**
 * One entry below {@code chamberHeaters:} in config.yml: a Panda Breath that publishes to the
 * same MQTT broker (firmware 1.0.4+, "Bind a Broker"), and the printer it belongs to. The entry's
 * key is the heater name and becomes part of its MQTT topics.
 *
 * @param name    heater name, used in the bridge's topics
 * @param enabled false skips the entry
 * @param printer name of the printer (from {@code printers:}) the heater is installed in, or null to
 *                find it by the printer IP the Panda Breath reports ({@code printer_ip})
 * @param device  device id of the Panda Breath, as in its topic {@code panda_breath/<device id>/state}
 *                (e.g. {@code ACEBE6913ABC}), or a full topic base if it contains a '/'
 * @param autoMode how the device's auto mode is evaluated for the printer's bed target
 */
public record ChamberHeaterSettings(String name, boolean enabled, String printer, String device, AutoMode autoMode) {

    /** Highest target the stock Panda Breath firmware accepts. */
    public static final int MAX_TARGET = 60;

    /**
     * Evaluation of the Panda Breath's auto mode. The bridge only reads: it never switches the
     * device. The device does not report whether its heater is running, so while it is switched on
     * in auto mode, the bridge counts it as heating when the printer prints and the printer's bed
     * target is at least {@code heaterThreshold} (the device's "Heater Activation Threshold").
     *
     * @param enabled           false: auto mode never counts as heating
     * @param heaterThreshold   bed target in °C from which the heater runs, null = the device's own setting
     * @param targetTemperature chamber target in °C reported while heating, null = the device's own setting
     */
    public record AutoMode(boolean enabled, Integer heaterThreshold, Integer targetTemperature) {

        static final AutoMode DEFAULT = new AutoMode(true, null, null);

        static AutoMode fromMap(Object section) {
            if (!(section instanceof Map<?, ?> m)) {
                return DEFAULT;
            }
            boolean enabled = bool(m.get("enabled"), true);
            Long threshold = m.get("heaterThreshold") == null || String.valueOf(m.get("heaterThreshold")).isBlank()
                    ? null : num(m.get("heaterThreshold"), 0);
            if (threshold != null && (threshold < 0 || threshold > 150)) {
                throw new IllegalArgumentException("'autoMode.heaterThreshold' must be 0 to 150, or empty for the device's setting");
            }
            Long target = m.get("targetTemperature") == null || String.valueOf(m.get("targetTemperature")).isBlank()
                    ? null : num(m.get("targetTemperature"), 0);
            if (target != null && (target < 1 || target > MAX_TARGET)) {
                throw new IllegalArgumentException("'autoMode.targetTemperature' must be 1 to " + MAX_TARGET
                        + ", or empty for the device's setting");
            }
            return new AutoMode(enabled, threshold == null ? null : threshold.intValue(),
                    target == null ? null : target.intValue());
        }
    }

    public static ChamberHeaterSettings fromMap(String name, Map<?, ?> m) {
        if (name.isEmpty() || name.contains("/") || name.contains("+") || name.contains("#")) {
            throw new IllegalArgumentException("name must not be empty or contain '/', '+' or '#'");
        }
        String printer = str(m.get("printer"));
        if (m.get("device") instanceof Number) {
            // YAML turns ids like 000000000000 or 12E345 into numbers and loses digits
            throw new IllegalArgumentException("write 'device' in quotes, e.g. device: '" + m.get("device") + "'");
        }
        String device = str(m.get("device"));
        if (device == null) {
            throw new IllegalArgumentException("'device' is missing (the id from panda_breath/<device id>/state)");
        }
        if (device.contains("+") || device.contains("#")) {
            throw new IllegalArgumentException("'device' must not contain MQTT wildcards");
        }
        if (device.endsWith("/")) {
            device = device.substring(0, device.length() - 1);
        }
        return new ChamberHeaterSettings(name, bool(m.get("enabled"), true), printer, device,
                AutoMode.fromMap(m.get("autoMode")));
    }

    /** Topic prefix the Panda Breath firmware publishes under. */
    public static final String PANDA_PREFIX = "panda_breath";

    /** @return the device's topic base, {@code panda_breath/<device id>} */
    public String topicBase() {
        return device.contains("/") ? device : PANDA_PREFIX + "/" + device;
    }

    private static boolean bool(Object o, boolean def) {
        if (o == null) {
            return def;
        }
        return o instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(o).trim());
    }

    private static long num(Object o, long def) {
        if (o == null || String.valueOf(o).isBlank()) {
            return def;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + o);
        }
    }

    private static String str(Object o) {
        return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o).trim();
    }
}
