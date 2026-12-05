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
 * @param printer name of the printer (from {@code printers:}) the heater is installed in
 * @param device  device id of the Panda Breath, as in its topic {@code panda_breath/<device id>/state}
 *                (e.g. {@code ACEBE6913ABC}), or a full topic base if it contains a '/'
 */
public record ChamberHeaterSettings(String name, boolean enabled, String printer, String device) {

    public static ChamberHeaterSettings fromMap(String name, Map<?, ?> m) {
        if (name.isEmpty() || name.contains("/") || name.contains("+") || name.contains("#")) {
            throw new IllegalArgumentException("name must not be empty or contain '/', '+' or '#'");
        }
        String printer = str(m.get("printer"));
        if (printer == null) {
            throw new IllegalArgumentException("'printer' is missing");
        }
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
        Object enabled = m.get("enabled");
        boolean on = enabled == null || (enabled instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(enabled).trim()));
        return new ChamberHeaterSettings(name, on, printer, device);
    }

    /** Topic prefix the Panda Breath firmware publishes under. */
    public static final String PANDA_PREFIX = "panda_breath";

    /** @return the device's topic base, {@code panda_breath/<device id>} */
    public String topicBase() {
        return device.contains("/") ? device : PANDA_PREFIX + "/" + device;
    }

    private static String str(Object o) {
        return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o).trim();
    }
}
