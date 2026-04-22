package com.genymobile.scrcpy.device;

import com.genymobile.scrcpy.control.ControlChannel;
import com.genymobile.scrcpy.util.IO;
import com.genymobile.scrcpy.util.Ln;
import com.genymobile.scrcpy.util.StringUtils;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class DesktopConnection implements Closeable {

    private static final int DEVICE_NAME_FIELD_LENGTH = 64;

    private static final String SOCKET_NAME_PREFIX = "scrcpy";

    private final LocalSocket videoSocket;
    private final FileDescriptor videoFd;

    private final LocalSocket audioSocket;
    private final FileDescriptor audioFd;

    private final LocalSocket controlSocket;
    private final ControlChannel controlChannel;

    private DesktopConnection(LocalSocket videoSocket, LocalSocket audioSocket, LocalSocket controlSocket) throws IOException {
        this.videoSocket = videoSocket;
        this.audioSocket = audioSocket;
        this.controlSocket = controlSocket;

        videoFd = videoSocket != null ? videoSocket.getFileDescriptor() : null;
        audioFd = audioSocket != null ? audioSocket.getFileDescriptor() : null;
        controlChannel = controlSocket != null ? new ControlChannel(controlSocket) : null;
    }

    private static LocalSocket connect(String abstractName) throws IOException {
        LocalSocket localSocket = new LocalSocket();
        localSocket.connect(new LocalSocketAddress(abstractName));
        return localSocket;
    }

    private static String getSocketName(int scid) {
        if (scid == -1) {
            // If no SCID is set, use "scrcpy" to simplify using scrcpy-server alone
            return SOCKET_NAME_PREFIX;
        }

        return SOCKET_NAME_PREFIX + String.format("_%08x", scid);
    }

    public static DesktopConnection open(int scid, boolean tunnelForward, boolean video, boolean audio, boolean control, boolean sendDummyByte)
            throws IOException {
        String socketName = getSocketName(scid);
        // Codex: This log mirrors the host-side connection summary so XCAL can
        // verify scid, tunnel direction, and enabled streams from both sides.
        Ln.i("Desktop connection opening: socket=" + socketName + ", tunnelForward=" + tunnelForward + ", video=" + video + ", audio=" + audio
                + ", control=" + control + ", sendDummyByte=" + sendDummyByte);

        LocalSocket videoSocket = null;
        LocalSocket audioSocket = null;
        LocalSocket controlSocket = null;
        try {
            if (tunnelForward) {
                // Codex: In XCAL manual mode this is the Android-side
                // localabstract socket that adb forward must target.
                Ln.i("Opening device local server socket: " + socketName);
                try (LocalServerSocket localServerSocket = new LocalServerSocket(socketName)) {
                    Ln.i("Device local server socket opened: " + socketName);
                    if (video) {
                        // Codex: The first accepted stream is normally video;
                        // host reads the dummy byte from this stream.
                        Ln.i("Waiting for video socket from desktop");
                        videoSocket = localServerSocket.accept();
                        Ln.i("Video socket accepted from desktop");
                        if (sendDummyByte) {
                            // send one byte so the client may read() to detect a connection error
                            videoSocket.getOutputStream().write(0);
                            // Codex: This unblocks the host-side connect probe.
                            Ln.d("Dummy byte sent on video socket");
                            sendDummyByte = false;
                        }
                    }
                    if (audio) {
                        // Codex: Audio must be accepted in the same order as
                        // the host connects the second stream.
                        Ln.i("Waiting for audio socket from desktop");
                        audioSocket = localServerSocket.accept();
                        Ln.i("Audio socket accepted from desktop");
                        if (sendDummyByte) {
                            // send one byte so the client may read() to detect a connection error
                            audioSocket.getOutputStream().write(0);
                            // Codex: This is used only when video is disabled.
                            Ln.d("Dummy byte sent on audio socket");
                            sendDummyByte = false;
                        }
                    }
                    if (control) {
                        // Codex: If the server stops here, compare host
                        // --no-control with server control=false.
                        Ln.i("Waiting for control socket from desktop");
                        controlSocket = localServerSocket.accept();
                        Ln.i("Control socket accepted from desktop");
                        if (sendDummyByte) {
                            // send one byte so the client may read() to detect a connection error
                            controlSocket.getOutputStream().write(0);
                            // Codex: This is used only when video/audio are disabled.
                            Ln.d("Dummy byte sent on control socket");
                            sendDummyByte = false;
                        }
                    }
                }
            } else {
                if (video) {
                    // Codex: Reverse mode connects from Android to the host
                    // listener using the same socket name.
                    Ln.i("Connecting video socket to desktop: " + socketName);
                    videoSocket = connect(socketName);
                    Ln.i("Video socket connected to desktop");
                }
                if (audio) {
                    // Codex: Keep reverse-mode stream ordering visible too.
                    Ln.i("Connecting audio socket to desktop: " + socketName);
                    audioSocket = connect(socketName);
                    Ln.i("Audio socket connected to desktop");
                }
                if (control) {
                    // Codex: Control connection is the last reverse stream.
                    Ln.i("Connecting control socket to desktop: " + socketName);
                    controlSocket = connect(socketName);
                    Ln.i("Control socket connected to desktop");
                }
            }
        } catch (IOException | RuntimeException e) {
            // Codex: Preserve the exception stack so server-side socket bind,
            // accept, and connect failures are visible in adb/logcat output.
            Ln.e("Desktop connection failed: socket=" + socketName + ", tunnelForward=" + tunnelForward, e);
            if (videoSocket != null) {
                videoSocket.close();
            }
            if (audioSocket != null) {
                audioSocket.close();
            }
            if (controlSocket != null) {
                controlSocket.close();
            }
            throw e;
        }

        return new DesktopConnection(videoSocket, audioSocket, controlSocket);
    }

    private LocalSocket getFirstSocket() {
        if (videoSocket != null) {
            return videoSocket;
        }
        if (audioSocket != null) {
            return audioSocket;
        }
        return controlSocket;
    }

    public void shutdown() throws IOException {
        if (videoSocket != null) {
            videoSocket.shutdownInput();
            videoSocket.shutdownOutput();
        }
        if (audioSocket != null) {
            audioSocket.shutdownInput();
            audioSocket.shutdownOutput();
        }
        if (controlSocket != null) {
            controlSocket.shutdownInput();
            controlSocket.shutdownOutput();
        }
    }

    public void close() throws IOException {
        if (videoSocket != null) {
            videoSocket.close();
        }
        if (audioSocket != null) {
            audioSocket.close();
        }
        if (controlSocket != null) {
            controlSocket.close();
        }
    }

    public void sendDeviceMeta(String deviceName) throws IOException {
        byte[] buffer = new byte[DEVICE_NAME_FIELD_LENGTH];

        byte[] deviceNameBytes = deviceName.getBytes(StandardCharsets.UTF_8);
        int len = StringUtils.getUtf8TruncationIndex(deviceNameBytes, DEVICE_NAME_FIELD_LENGTH - 1);
        System.arraycopy(deviceNameBytes, 0, buffer, 0, len);
        // byte[] are always 0-initialized in java, no need to set '\0' explicitly

        FileDescriptor fd = getFirstSocket().getFileDescriptor();
        IO.writeFully(fd, buffer, 0, buffer.length);
    }

    public FileDescriptor getVideoFd() {
        return videoFd;
    }

    public FileDescriptor getAudioFd() {
        return audioFd;
    }

    public ControlChannel getControlChannel() {
        return controlChannel;
    }
}
