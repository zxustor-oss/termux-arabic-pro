package com.termux.app;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Persists interactive terminal sessions (working directory, session title, active tab,
 * and ANSI screen/scrollback transcript) so sessions survive unexpected process termination
 * by Android in the background.
 */
public final class TermuxSessionStateStore {

    private static final String LOG_TAG = "TermuxSessionStateStore";
    private static final String STATE_DIR_NAME = "session_state";
    private static final String SESSIONS_FILE_NAME = "sessions.json";
    private static final int MAX_TRANSCRIPT_LINES = 1500;
    private static final int MAX_TRANSCRIPT_BYTES = 256 * 1024;

    private static final Object LOCK = new Object();

    public static final class SavedSession {
        public final String sessionName;
        public final String workingDirectory;
        public final boolean isFailsafe;
        @Nullable
        public final byte[] transcriptBytes;

        public SavedSession(@Nullable String sessionName,
                            @NonNull String workingDirectory,
                            boolean isFailsafe,
                            @Nullable byte[] transcriptBytes) {
            this.sessionName = sessionName;
            this.workingDirectory = workingDirectory;
            this.isFailsafe = isFailsafe;
            this.transcriptBytes = transcriptBytes;
        }
    }

    public static final class SavedState {
        public final int currentIndex;
        public final List<SavedSession> sessions;

        public SavedState(int currentIndex, List<SavedSession> sessions) {
            this.currentIndex = currentIndex;
            this.sessions = sessions;
        }
    }

    private TermuxSessionStateStore() {
    }

    private static File getStateDir(@NonNull Context context) {
        return new File(context.getNoBackupFilesDir(), STATE_DIR_NAME);
    }

    public static boolean hasSavedSessions(@NonNull Context context) {
        synchronized (LOCK) {
            File stateFile = new File(getStateDir(context), SESSIONS_FILE_NAME);
            return stateFile.isFile() && stateFile.length() > 0;
        }
    }

    public static void clearSavedSessions(@NonNull Context context) {
        synchronized (LOCK) {
            File dir = getStateDir(context);
            if (!dir.isDirectory()) return;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    public static void saveSessions(@NonNull Context context,
                                    @Nullable List<TermuxSession> termuxSessions,
                                    @Nullable TerminalSession currentTerminalSession) {
        if (termuxSessions == null || termuxSessions.isEmpty()) return;

        synchronized (LOCK) {
            try {
                File dir = getStateDir(context);
                if (!dir.exists() && !dir.mkdirs()) {
                    Logger.logError(LOG_TAG, "Failed to create session state directory: " + dir.getAbsolutePath());
                    return;
                }

                JSONArray sessionsArray = new JSONArray();
                int savedCurrentIndex = 0;
                int savedCount = 0;

                for (int i = 0; i < termuxSessions.size(); i++) {
                    TermuxSession termuxSession = termuxSessions.get(i);
                    if (termuxSession == null) continue;

                    ExecutionCommand cmd = termuxSession.getExecutionCommand();
                    if (cmd != null && cmd.isPluginExecutionCommandWithPendingResult()) {
                        continue;
                    }

                    TerminalSession terminalSession = termuxSession.getTerminalSession();
                    if (terminalSession == null) continue;

                    if (terminalSession.equals(currentTerminalSession)) {
                        savedCurrentIndex = savedCount;
                    }

                    String cwd = terminalSession.getCwd();
                    if (cwd == null || cwd.isEmpty() || !new File(cwd).isDirectory()) {
                        cwd = (cmd != null && cmd.workingDirectory != null && !cmd.workingDirectory.isEmpty())
                            ? cmd.workingDirectory
                            : TermuxConstants.TERMUX_HOME_DIR_PATH;
                    }

                    byte[] transcriptBytes = null;
                    TerminalEmulator emulator = terminalSession.getEmulator();
                    if (emulator != null && emulator.getScreen() != null) {
                        String transcript = emulator.getScreen().getTranscriptWithAnsiEscapeSequences(MAX_TRANSCRIPT_LINES);
                        if (transcript != null && !transcript.isEmpty()) {
                            transcriptBytes = truncateTailUtf8(transcript.getBytes(StandardCharsets.UTF_8), MAX_TRANSCRIPT_BYTES);
                        }
                    } else {
                        byte[] pending = terminalSession.getInitialTranscript();
                        if (pending != null && pending.length > 0) {
                            transcriptBytes = pending;
                        }
                    }

                    String transcriptFileName = "transcript_" + savedCount + ".ansi";
                    File transcriptFile = new File(dir, transcriptFileName);
                    if (transcriptBytes != null && transcriptBytes.length > 0) {
                        writeFileAtomic(transcriptFile, transcriptBytes);
                    } else if (transcriptFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        transcriptFile.delete();
                    }

                    JSONObject obj = new JSONObject();
                    obj.put("sessionName", terminalSession.mSessionName != null ? terminalSession.mSessionName : JSONObject.NULL);
                    obj.put("workingDirectory", cwd);
                    obj.put("isFailsafe", cmd != null && cmd.isFailsafe);
                    obj.put("transcriptFile", (transcriptBytes != null && transcriptBytes.length > 0) ? transcriptFileName : JSONObject.NULL);
                    sessionsArray.put(obj);
                    savedCount++;
                }

                if (savedCount == 0) return;

                // Delete stale transcript files from previously larger session counts.
                File[] existing = dir.listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        String name = f.getName();
                        if (name.startsWith("transcript_") && name.endsWith(".ansi")) {
                            try {
                                int idx = Integer.parseInt(name.substring("transcript_".length(), name.length() - ".ansi".length()));
                                if (idx >= savedCount) {
                                    //noinspection ResultOfMethodCallIgnored
                                    f.delete();
                                }
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }

                JSONObject root = new JSONObject();
                root.put("version", 1);
                root.put("currentIndex", Math.max(0, Math.min(savedCurrentIndex, savedCount - 1)));
                root.put("sessions", sessionsArray);

                writeFileAtomic(new File(dir, SESSIONS_FILE_NAME), root.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to save session state", e);
            }
        }
    }

    @Nullable
    public static SavedState loadSavedSessions(@NonNull Context context) {
        synchronized (LOCK) {
            File dir = getStateDir(context);
            File stateFile = new File(dir, SESSIONS_FILE_NAME);
            if (!stateFile.isFile() || stateFile.length() == 0) return null;

            try {
                byte[] raw = readFileBytes(stateFile);
                if (raw == null || raw.length == 0) return null;

                JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                JSONArray sessionsArray = root.optJSONArray("sessions");
                if (sessionsArray == null || sessionsArray.length() == 0) return null;

                List<SavedSession> sessions = new ArrayList<>(sessionsArray.length());
                for (int i = 0; i < sessionsArray.length(); i++) {
                    JSONObject obj = sessionsArray.optJSONObject(i);
                    if (obj == null) continue;

                    String sessionName = obj.isNull("sessionName") ? null : obj.optString("sessionName", null);
                    String cwd = obj.optString("workingDirectory", TermuxConstants.TERMUX_HOME_DIR_PATH);
                    if (cwd.isEmpty() || !new File(cwd).isDirectory()) {
                        cwd = TermuxConstants.TERMUX_HOME_DIR_PATH;
                    }
                    boolean isFailsafe = obj.optBoolean("isFailsafe", false);

                    byte[] transcriptBytes = null;
                    if (!obj.isNull("transcriptFile")) {
                        String transcriptFileName = obj.optString("transcriptFile", null);
                        if (transcriptFileName != null && !transcriptFileName.isEmpty()) {
                            File tf = new File(dir, transcriptFileName);
                            if (tf.isFile() && tf.length() > 0) {
                                transcriptBytes = readFileBytes(tf);
                            }
                        }
                    }

                    sessions.add(new SavedSession(sessionName, cwd, isFailsafe, transcriptBytes));
                }

                if (sessions.isEmpty()) return null;

                int currentIndex = root.optInt("currentIndex", 0);
                if (currentIndex < 0 || currentIndex >= sessions.size()) {
                    currentIndex = 0;
                }
                return new SavedState(currentIndex, sessions);
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to load saved session state", e);
                return null;
            }
        }
    }

    private static byte[] truncateTailUtf8(byte[] data, int maxBytes) {
        if (data.length <= maxBytes) return data;
        int start = data.length - maxBytes;
        // Advance past any UTF-8 continuation bytes (10xxxxxx) and preferably to the next newline
        while (start < data.length && (data[start] & 0xC0) == 0x80) {
            start++;
        }
        int newlineIdx = start;
        while (newlineIdx < data.length && newlineIdx - start < 4096 && data[newlineIdx] != '\n') {
            newlineIdx++;
        }
        if (newlineIdx < data.length && data[newlineIdx] == '\n' && newlineIdx + 1 < data.length) {
            start = newlineIdx + 1;
        }
        int len = data.length - start;
        byte[] out = new byte[len];
        System.arraycopy(data, start, out, 0, len);
        return out;
    }

    private static void writeFileAtomic(File target, byte[] data) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(data);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    @Nullable
    private static byte[] readFileBytes(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed reading file: " + file.getAbsolutePath(), e);
            return null;
        }
    }

}
