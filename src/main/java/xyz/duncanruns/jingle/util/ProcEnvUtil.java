package xyz.duncanruns.jingle.util;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.ptr.IntByReference;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.NonNull;
import xyz.duncanruns.jingle.Jingle;
import xyz.duncanruns.jingle.win32.NtDll;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Utility for reading environment variables of another process by PID.
 * Unlike the command line, Windows has no NtQueryInformationProcess class for the environment,
 * so the PEB -> RTL_USER_PROCESS_PARAMETERS chain has to be walked manually.
 */
public class ProcEnvUtil {
    private static final int PROCESS_BASIC_INFORMATION_CLASS = 0;

    private static final int PEB_OFFSET_PROCESS_PARAMETERS = 0x20;
    private static final int PARAMS_OFFSET_ENVIRONMENT = 0x80;
    private static final int PARAMS_OFFSET_ENVIRONMENT_SIZE = 0x3F0;

    // PROCESS_BASIC_INFORMATION layout: ExitStatus, PebBaseAddress, AffinityMask, BasePriority, UniqueProcessId, InheritedFromUniqueProcessId
    private static final int PBI_SIZE = 6 * Native.POINTER_SIZE;
    private static final int PBI_OFFSET_PEB = Native.POINTER_SIZE;

    private static final long MAX_ENV_BYTES = 16L * 1024 * 1024;

    /**
     * Reads the environment variables of another process by PID.
     */
    public static Optional<Map<String, String>> getEnvironmentVariablesFromPid(long pid) {
        return getEnvironmentVariablesFromPid(pid, false);
    }

    /**
     * Reads the environment variables of another process by PID.
     */
    public static Optional<Map<String, String>> getEnvironmentVariablesFromPid(long pid, boolean suppressErrors) {
        if (pid < 0 || pid > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("Invalid pid: " + pid);
        }

        try {
            return Optional.of(getEnvironmentNative(pid));
        } catch (UnsupportedArchitectureException e) {
            if (!suppressErrors) Jingle.log(Level.WARN, e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            if (!suppressErrors) Jingle.logError("Failed to get environment variables via native method.", e);
            return Optional.empty();
        }
    }

    private static @NonNull Map<String, String> getEnvironmentNative(long pid) {
        HANDLE process = Kernel32.INSTANCE.OpenProcess(
                WinNT.PROCESS_QUERY_LIMITED_INFORMATION | WinNT.PROCESS_VM_READ, false, (int) pid);
        if (process == null) {
            int err = Kernel32.INSTANCE.GetLastError();
            throw new IllegalStateException("OpenProcess failed for pid " + pid + " (Win32 error " + err + ")");
        }
        try {
            if (Native.POINTER_SIZE != 8) {
                throw new UnsupportedArchitectureException(
                        "32-bit Jingle or Minecraft processes are unsupported. Run Jingle and Minecraft as 64-bit processes.");
            }
            IntByReference isWow64 = new IntByReference();
            if (Kernel32.INSTANCE.IsWow64Process(process, isWow64) && isWow64.getValue() != 0) {
                throw new UnsupportedArchitectureException(
                        "32-bit Minecraft process " + pid + " is unsupported. Run Minecraft as a 64-bit process.");
            }
            return queryEnvironment(process, pid);
        } finally {
            Kernel32.INSTANCE.CloseHandle(process);
        }
    }

    private static Map<String, String> queryEnvironment(HANDLE process, long pid) {
        // Get the PEB address
        Memory pbi = new Memory(PBI_SIZE);
        IntByReference needed = new IntByReference();
        int status = NtDll.INSTANCE.NtQueryInformationProcess(
                process, PROCESS_BASIC_INFORMATION_CLASS, pbi, (int) pbi.size(), needed);
        if (status < 0) {
            throw new IllegalStateException(String.format("NtQueryInformationProcess failed for pid %d (NTSTATUS 0x%08X)", pid, status));
        }
        Pointer peb = pbi.getPointer(PBI_OFFSET_PEB);
        if (peb == null) {
            throw new IllegalStateException("Null PEB address for pid " + pid);
        }

        // PEB -> ProcessParameters
        Pointer params = new Pointer(readPointerSized(process, Pointer.nativeValue(peb) + PEB_OFFSET_PROCESS_PARAMETERS, pid));
        long paramsAddr = Pointer.nativeValue(params);
        if (paramsAddr == 0) {
            throw new IllegalStateException("Null ProcessParameters for pid " + pid);
        }

        // ProcessParameters -> Environment pointer and size
        long envAddr = readPointerSized(process, paramsAddr + PARAMS_OFFSET_ENVIRONMENT, pid);
        long envSize = readInt(process, paramsAddr + PARAMS_OFFSET_ENVIRONMENT_SIZE, pid);
        if (envAddr == 0 || envSize <= 0) {
            return new LinkedHashMap<>();
        }
        if (envSize > MAX_ENV_BYTES) {
            throw new IllegalStateException("Implausible environment size " + envSize + " for pid " + pid + " (offsets may be wrong for this process)");
        }

        // Read the environment block (exact size, so no partial-copy errors from over-reading)
        Memory buffer = new Memory(envSize);
        readMemory(process, envAddr, buffer, (int) envSize, pid);

        return parseEnvironment(buffer.getCharArray(0, (int) (envSize / 2)));
    }

    private static Map<String, String> parseEnvironment(char[] chars) {
        Map<String, String> env = new LinkedHashMap<>();
        int start = 0;
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] != '\0') continue;
            if (i == start) break; // empty entry = double-null terminator
            String var = new String(chars, start, i - start);
            start = i + 1;
            int idx = var.indexOf('=');
            if (idx > 0) { // idx == 0 are hidden entries like "=C:=C:\"
                env.put(var.substring(0, idx), var.substring(idx + 1));
            }
        }
        return env;
    }

    private static long readPointerSized(HANDLE process, long address, long pid) {
        Memory buffer = new Memory(Native.POINTER_SIZE);
        readMemory(process, new Pointer(address), buffer, Native.POINTER_SIZE, pid);
        return Native.POINTER_SIZE == 8 ? buffer.getLong(0) : buffer.getInt(0) & 0xFFFFFFFFL;
    }

    private static long readInt(HANDLE process, long address, long pid) {
        Memory buffer = new Memory(Integer.BYTES);
        readMemory(process, new Pointer(address), buffer, Integer.BYTES, pid);
        return buffer.getInt(0) & 0xFFFFFFFFL;
    }

    private static void readMemory(HANDLE process, long address, Memory out, int size, long pid) {
        readMemory(process, new Pointer(address), out, size, pid);
    }

    private static void readMemory(HANDLE process, Pointer address, Memory out, int size, long pid) {
        IntByReference bytesRead = new IntByReference();
        boolean ok = Kernel32.INSTANCE.ReadProcessMemory(process, address, out, size, bytesRead);
        if (!ok || bytesRead.getValue() != size) {
            int err = Kernel32.INSTANCE.GetLastError();
            throw new IllegalStateException("ReadProcessMemory failed for pid " + pid + " (Win32 error " + err + ")");
        }
    }

    private static class UnsupportedArchitectureException extends IllegalStateException {
        private UnsupportedArchitectureException(String message) {
            super(message);
        }
    }
}