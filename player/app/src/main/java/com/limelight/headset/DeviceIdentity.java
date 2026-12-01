package com.limelight.headset;

import android.os.Build;

/**
 * What the device says it is, the four Build fields detection reads. Kept
 * apart from Build so detection is a pure function a test can hand any
 * device to. A field the build leaves null reads as empty.
 */
public final class DeviceIdentity {

    public final String manufacturer;
    public final String brand;
    public final String model;
    public final String device;
    public final String product;

    public DeviceIdentity(String manufacturer, String brand, String model, String device) {
        this(manufacturer, brand, model, device, "");
    }

    public DeviceIdentity(String manufacturer, String brand, String model, String device,
                          String product) {
        this.manufacturer = manufacturer != null ? manufacturer : "";
        this.brand = brand != null ? brand : "";
        this.model = model != null ? model : "";
        this.device = device != null ? device : "";
        this.product = product != null ? product : "";
    }

    /** This device. */
    public static DeviceIdentity ofBuild() {
        return new DeviceIdentity(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE,
                Build.PRODUCT);
    }

    boolean manufacturerIs(String name) {
        return manufacturer.equalsIgnoreCase(name);
    }

    boolean brandIs(String name) {
        return brand.equalsIgnoreCase(name);
    }

    boolean modelIs(String name) {
        return model.equalsIgnoreCase(name);
    }

    boolean deviceIs(String name) {
        return device.equalsIgnoreCase(name);
    }

    boolean modelStartsWith(String prefix) {
        return model.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    boolean deviceStartsWith(String prefix) {
        return device.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    boolean productIs(String name) {
        return product.equalsIgnoreCase(name);
    }

    boolean productStartsWith(String prefix) {
        return product.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** Manufacturer, model and board, the way the perf profile line has always put them. */
    @Override
    public String toString() {
        return manufacturer + " " + model + "/" + device;
    }
}
