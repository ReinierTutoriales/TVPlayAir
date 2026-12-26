package com.tvplayair.receiver.ipc;

import com.tvplayair.receiver.ipc.ITvPlayCallback;

interface ITvPlaySession {
    oneway void registerCallback(ITvPlayCallback callback);
    oneway void unregisterCallback(ITvPlayCallback callback);
    oneway void setProjectionVisible(boolean visible);
    oneway void setAutoOpenVisual(boolean enabled);
    oneway void startServer();
    oneway void updatePlaybackTelemetry(ITvPlayCallback source, long playbackId, long resumePositionMs,
                                 double durationSec, double positionSec,
                                 double livePositionSec, float rate, boolean isPlaying, boolean isBuffering, boolean isReady);
    oneway void setDirectPlaybackIntent(ITvPlayCallback source, long playbackId, String command);
    oneway void finishDirectPlayback(ITvPlayCallback source, long playbackId, boolean endedNaturally);
    oneway void stopMirroring(ITvPlayCallback source);
    oneway void sendDacpCommand(ITvPlayCallback source, int audioGeneration, String command);
    oneway void configureAdvertising(int maxWidth, int maxHeight, boolean hevcEnabled, String serviceName);
}
