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


package de.mirranet.snapmaker;

/**
 * A chamber heater the printer's Klipper knows as {@code [heater_generic <name>]}, such as the BIQU
 * Panda Breath with the U1 Extended Firmware (object {@code heater_generic panda_breath}).
 *
 * <p>The heater values come from the {@code heater_generic} object. If Klipper also has an object
 * with the plain name (the Panda Breath module {@code [panda_breath]} provides one), the device
 * details are taken from there; otherwise they are {@code null}.
 *
 * @param name                   Klipper heater name, e.g. {@code panda_breath}
 * @param temperature            chamber temperature in °C
 * @param target                 target temperature set in Klipper (M141/M191) in °C, 0 = off
 * @param power                  heater output 0..1
 * @param deviceConnected        the Klipper module is connected to the device
 * @param deviceHeating          the device reports its heating as switched on ({@code work_on})
 * @param workMode               device mode: {@code auto}, {@code always_on} or {@code filament_drying}
 * @param deviceTarget           target the device itself is holding in °C
 * @param heaterTemperature      temperature of the heating element in °C
 * @param autoEnabled            the device holds the temperature on its own (auto mode, M141/M191)
 * @param autoTarget             target of the auto mode in °C
 * @param dryingActive           filament drying is running
 * @param dryingRemainingMinutes remaining drying time in minutes
 */
public record ChamberHeaterStatus(String name,
                                  Double temperature,
                                  Double target,
                                  Double power,
                                  Boolean deviceConnected,
                                  Boolean deviceHeating,
                                  String workMode,
                                  Double deviceTarget,
                                  Double heaterTemperature,
                                  Boolean autoEnabled,
                                  Double autoTarget,
                                  Boolean dryingActive,
                                  Integer dryingRemainingMinutes) {

    /**
     * @return true while the heater works for the printer: a Klipper target is set, the device
     * holds a temperature in auto mode, or it heats outside of filament drying
     */
    public boolean active() {
        if (target != null && target > 0) {
            return true;
        }
        if (Boolean.TRUE.equals(autoEnabled)) {
            return true;
        }
        return Boolean.TRUE.equals(deviceHeating) && !Boolean.TRUE.equals(dryingActive)
                && !"filament_drying".equals(workMode);
    }

    static String workMode(Integer code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case 1 -> "auto";
            case 2 -> "always_on";
            case 3 -> "filament_drying";
            default -> "unknown_" + code;
        };
    }
}
