package com.smpcam;

public enum CameraMode {
    FIRST_PERSON("first_person"),
    THIRD_PERSON("third_person"),
    DISTANT("distant");

    public final String id;

    CameraMode(String id) {
        this.id = id;
    }

    public String translationKey() {
        return "smpcam.mode." + id;
    }

    public CameraMode next() {
        CameraMode[] all = values();
        return all[(ordinal() + 1) % all.length];
    }
}
