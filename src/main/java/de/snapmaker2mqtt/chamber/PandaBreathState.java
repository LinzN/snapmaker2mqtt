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

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * State a Panda Breath publishes on {@code panda_breath/<device id>/state} (firmware 1.0.4+), e.g.
 * <pre>
 * {"chamber_temp":21,"work_on":"ON","mode":"auto mode","filament_drying_mode":"custom","target_temp":60,
 *  "filter_temp":85,"heater_temp":85,"custom_temp":60,"custom_timer":12,"drying_remaining_min":720,
 *  "drying_running":"OFF","printer_ip":"10.50.0.101","printer_name":"lava","printer_bind":"unbind"}
 * </pre>
 * Values the device did not send are {@code null}.
 *
 * @param chamberTemperature      chamber temperature in °C
 * @param switchedOn              {@code work_on}: heating switched on (in auto mode: auto mode armed)
 * @param mode                    {@code auto}, {@code always_on} or {@code filament_drying}; unknown values as sent
 * @param targetTemperature       target chamber temperature in °C
 * @param filterTemperature       auto mode: temperature from which the filter runs, °C
 * @param heaterTriggerTemperature auto mode: temperature from which the heater runs, °C
 * @param dryingActive            filament drying is running
 * @param dryingTemperature       drying temperature in °C
 * @param dryingHours             drying duration in hours
 * @param dryingRemainingMinutes  remaining drying time in minutes
 * @param dryingProfile           {@code filament_drying_mode}, e.g. {@code custom}
 * @param boundPrinterName        printer the device itself is set up for, e.g. {@code lava}
 * @param boundPrinterIp          IP of that printer
 * @param boundPrinterState       {@code printer_bind}, e.g. {@code unbind}
 */
public record PandaBreathState(Double chamberTemperature,
                               Boolean switchedOn,
                               String mode,
                               Double targetTemperature,
                               Double filterTemperature,
                               Double heaterTriggerTemperature,
                               Boolean dryingActive,
                               Double dryingTemperature,
                               Integer dryingHours,
                               Integer dryingRemainingMinutes,
                               String dryingProfile,
                               String boundPrinterName,
                               String boundPrinterIp,
                               String boundPrinterState) {

    /**
     * @return the parsed state, or null if the payload is not a JSON object
     */
    public static PandaBreathState parse(String payload) {
        JSONObject j;
        try {
            j = new JSONObject(payload);
        } catch (JSONException e) {
            return null;
        }
        Double minutes = num(j.opt("drying_remaining_min"));
        Double hours = num(j.opt("custom_timer"));
        return new PandaBreathState(
                num(j.opt("chamber_temp")),
                bool(j.opt("work_on")),
                mode(j.opt("mode")),
                num(j.opt("target_temp")),
                num(j.opt("filter_temp")),
                num(j.opt("heater_temp")),
                bool(j.opt("drying_running")),
                num(j.opt("custom_temp")),
                hours == null ? null : hours.intValue(),
                minutes == null ? null : minutes.intValue(),
                text(j.opt("filament_drying_mode")),
                text(j.opt("printer_name")),
                text(j.opt("printer_ip")),
                text(j.opt("printer_bind")));
    }

    /** @return true if switched on for chamber heating, i.e. on and not drying filament */
    public boolean heatingMode() {
        return Boolean.TRUE.equals(switchedOn) && !Boolean.TRUE.equals(dryingActive)
                && !"filament_drying".equals(mode);
    }

    static String mode(Object o) {
        if (o instanceof Number n) {
            return switch (n.intValue()) {
                case 1 -> "auto";
                case 2 -> "always_on";
                case 3 -> "filament_drying";
                default -> String.valueOf(n.intValue());
            };
        }
        String s = text(o);
        if (s == null) {
            return null;
        }
        String l = s.toLowerCase(Locale.ROOT);
        if (l.contains("auto")) {
            return "auto";
        }
        if (l.contains("dry")) {
            return "filament_drying";
        }
        if (l.contains("always") || l.contains("manual") || l.equals("on")) {
            return "always_on";
        }
        return l.replace(' ', '_');
    }

    private static Double num(Object o) {
        if (o instanceof Number n) {
            return Double.isNaN(n.doubleValue()) ? null : n.doubleValue();
        }
        String s = text(o);
        if (s == null) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Boolean bool(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof Number n) {
            return n.intValue() != 0;
        }
        String s = text(o);
        if (s == null) {
            return null;
        }
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "on", "true", "1", "yes" -> true;
            case "off", "false", "0", "no" -> false;
            default -> null;
        };
    }

    private static String text(Object o) {
        if (o == null || o == JSONObject.NULL) {
            return null;
        }
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
