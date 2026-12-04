package com.supershade.shizuku;

interface IShadeCommander {
    boolean exec(in String[] cmd);
    String execForOutput(in String[] cmd);
    /** JSON array of the media outputs for the app playing as pkg: {id, name, type, selected}. */
    String listAudioOutputs(String pkg);
    /** Moves pkg's playback to the output with this route id. */
    boolean selectAudioOutput(String pkg, String routeId);
}
