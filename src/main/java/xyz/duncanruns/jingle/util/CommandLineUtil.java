package xyz.duncanruns.jingle.util;

import com.github.tuupertunut.powershelllibjava.PowerShellExecutionException;
import com.sun.jna.*;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.ptr.IntByReference;
import org.apache.commons.exec.CommandLine;
import org.jspecify.annotations.NonNull;
import xyz.duncanruns.jingle.Jingle;
import xyz.duncanruns.jingle.win32.NtDll;

import java.io.IOException;
import java.util.*;
import java.util.function.Function;

/**
 * Utility for reading command line arguments of another process by PID.
 * Based on ProcEnvUtil but reads command line instead of environment variables.
 */
public class CommandLineUtil {
    private static final Function<@NonNull String, String> EMPTIER = s -> s.trim().isEmpty() ? null : s;

    /**
     * Reads the command line of another process by PID.
     */
    public static Optional<String> getCommandLineStringFromPid(long pid) {
        return getCommandLineStringFromPid(pid, false);
    }

    /**
     * Reads the command line of another process by PID.
     */
    public static Optional<String> getCommandLineStringFromPid(long pid, boolean suppressErrors) {
        if (pid < 0 || pid > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("Invalid pid: " + pid);
        }

        try {
            return Optional.of(getCommandLineNative(pid)).map(EMPTIER);
        } catch (Exception e) {
            if (!suppressErrors) Jingle.logError("Failed to get command line via native method.", e);
            try {
                return Optional.ofNullable(PowerShellUtil.execute(String.format("(Get-CimInstance Win32_Process -Filter 'ProcessId = %d').CommandLine", pid))).map(EMPTIER);
            } catch (PowerShellExecutionException | IOException e1) {
                if (!suppressErrors) Jingle.logError("Failed to get command line via powershell.", e1);
                return Optional.empty();
            }
        }
    }

    private static @NonNull String getCommandLineNative(long pid) {
        HANDLE process = Kernel32.INSTANCE.OpenProcess(
                WinNT.PROCESS_QUERY_LIMITED_INFORMATION | WinNT.PROCESS_VM_READ, false, (int) pid);
        if (process == null) {
            int err = Kernel32.INSTANCE.GetLastError();
            throw new IllegalStateException("OpenProcess failed for pid " + pid + " (Win32 error " + err + ")");
        }
        try {
            return queryCommandLine(process, pid);
        } finally {
            Kernel32.INSTANCE.CloseHandle(process);
        }
    }

    private static final int PROCESS_COMMAND_LINE_INFORMATION = 60;
    private static final int STATUS_BUFFER_OVERFLOW = 0x80000005;
    private static final int STATUS_INFO_LENGTH_MISMATCH = 0xC0000004;
    private static final int STATUS_BUFFER_TOO_SMALL = 0xC0000023;
    private static final int MAX_COMMAND_LINE_BYTES = 16 * 1024 * 1024;

    private static String queryCommandLine(HANDLE process, long pid) {
        int size = 1024;
        IntByReference needed = new IntByReference();

        for (int attempt = 0; attempt < 5; attempt++) {
            Memory buffer = new Memory(size);
            int status = NtDll.INSTANCE.NtQueryInformationProcess(
                    process, PROCESS_COMMAND_LINE_INFORMATION, buffer, size, needed);

            if (status == STATUS_BUFFER_OVERFLOW
                    || status == STATUS_INFO_LENGTH_MISMATCH
                    || status == STATUS_BUFFER_TOO_SMALL) {
                size = Math.max(needed.getValue(), size * 2);
                continue;
            }
            if (status < 0) {
                throw new IllegalStateException(String.format("NtQueryInformationProcess failed for pid %d (NTSTATUS 0x%08X)", pid, status));
            }

            int lengthBytes = buffer.getShort(0) & 0xFFFF;
            Pointer chars = buffer.getPointer(Native.POINTER_SIZE); // Buffer is pointer-aligned
            if (lengthBytes == 0 || chars == null) {
                return "";
            }
            if ((lengthBytes & 1) != 0) {
                throw new IllegalStateException("Invalid odd-length command line for pid " + pid);
            }
            if (lengthBytes > MAX_COMMAND_LINE_BYTES) {
                throw new IllegalStateException("Implausible command line length " + lengthBytes + " for pid " + pid);
            }

            Memory commandLine = new Memory(lengthBytes);
            IntByReference bytesRead = new IntByReference();
            boolean ok = Kernel32.INSTANCE.ReadProcessMemory(process, chars, commandLine, lengthBytes, bytesRead);
            if (!ok || bytesRead.getValue() != lengthBytes) {
                int err = Kernel32.INSTANCE.GetLastError();
                throw new IllegalStateException("ReadProcessMemory failed for pid " + pid + " (Win32 error " + err + ")");
            }
            return new String(commandLine.getCharArray(0, lengthBytes / 2));
        }
        throw new IllegalStateException("Could not size command line buffer for pid " + pid);
    }

    public static Map<String, String> extractOptions(List<String> args) {
        Map<String, String> outOptions = new HashMap<>();
        String keyToSet = null;
        for (String arg : args) {
            if (arg.startsWith("-")) {
                keyToSet = null;
                while (arg.startsWith("-")) arg = arg.substring(1);
                int equals = arg.indexOf("=");
                if (equals == -1) keyToSet = arg;
                else outOptions.put(arg.substring(0, equals), arg.substring(equals + 1));
            } else if (keyToSet != null) {
                outOptions.put(keyToSet, arg);
                keyToSet = null;
            }
        }
        return outOptions;
    }

    public static Optional<CommandLineArgs> getCommandLineArgs(long pid) {
        return getCommandLineArgs(pid, false);
    }

    public static Optional<CommandLineArgs> getCommandLineArgs(long pid, boolean suppressErrors) {
        try {
            return getCommandLineStringFromPid(pid)
                    .map(CommandLineUtil::getCommandLineArgs);
        } catch (Exception e) {
            if (!suppressErrors) Jingle.logError("Failed to process command line arguments.", e);
            return Optional.empty();
        }
    }

    public static CommandLineArgs getCommandLineArgs(String cmdLineStr) {
        CommandLine commandLine = CommandLine.parse(cmdLineStr);
        return new CommandLineArgs(commandLine.getArguments());
    }

    public static class CommandLineArgs {
        public static final CommandLineArgs EMPTY = new CommandLineArgs(new String[0]);
        public final List<String> args;
        public final Map<String, String> options;

        public CommandLineArgs(String[] args) {
            ArrayList<String> outArgs = new ArrayList<>(args.length);
            for (String arg : args) {
                if (arg.endsWith("\"") && arg.startsWith("\"")) {
                    arg = arg.substring(1, arg.length() - 1);
                }
                outArgs.add(arg);
            }
            this.args = Collections.unmodifiableList(outArgs);
            this.options = Collections.unmodifiableMap(extractOptions(outArgs));
        }

        public String getOption(String optionName) {
            return this.options.getOrDefault(optionName, null);
        }

        @Override
        public String toString() {
            return "CommandLineArgs{" +
                    "args=" + args +
                    ", options=" + options +
                    '}';
        }
    }

}