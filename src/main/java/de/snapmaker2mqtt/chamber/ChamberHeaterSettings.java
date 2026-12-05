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
 * One entry below {@code chamberHeaters:} in config.yml: a chamber heater (Panda Breath) and the
 * printer it belongs to. The entry's key is the heater name and becomes part of its MQTT topics.
 * The heater is read from that printer's Klipper, where the U1 Extended Firmware provides it as
 * {@code [heater_generic <klipperName>]}.
 *
 * @param name        heater name, used in the topics
 * @param enabled     false skips the entry
 * @param printer     name of the printer (from {@code printers:}) the heater is installed in
 * @param klipperName name of the heater in the printer's Klipper, {@code panda_breath} by default
 */
public record ChamberHeaterSettings(String name, boolean enabled, String printer, String klipperName) {

    public static ChamberHeaterSettings fromMap(String name, Map<?, ?> m) {
        if (name.isEmpty() || name.contains("/") || name.contains("+") || name.contains("#")) {
            throw new IllegalArgumentException("name must not be empty or contain '/', '+' or '#'");
        }
        String printer = str(m.get("printer"));
        if (printer == null) {
            throw new IllegalArgumentException("'printer' is missing");
        }
        String klipperName = str(m.get("klipperName"));
        if (klipperName == null) {
            klipperName = "panda_breath";
        }
        if (!klipperName.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("'klipperName' may only contain letters, digits and '_'");
        }
        Object enabled = m.get("enabled");
        boolean on = enabled == null || (enabled instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(enabled).trim()));
        return new ChamberHeaterSettings(name, on, printer, klipperName);
    }

    private static String str(Object o) {
        return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o).trim();
    }
}
