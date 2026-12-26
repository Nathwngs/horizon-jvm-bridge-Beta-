package net.fabricmc.loader.api;

public interface Version extends Comparable<Version> {
    String getFriendlyString();

    static Version parse(String raw) {
        String s = raw == null ? "0.0.0" : raw;
        return () -> s;
    }

    @Override
    default int compareTo(Version o) {
        return getFriendlyString().compareTo(o.getFriendlyString());
    }
}
