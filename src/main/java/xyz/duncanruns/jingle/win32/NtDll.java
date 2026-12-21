package xyz.duncanruns.jingle.win32;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.W32APIOptions;

public interface NtDll extends Library {
    NtDll INSTANCE = Native.load("Ntdll", NtDll.class, W32APIOptions.UNICODE_OPTIONS);

    int NtQueryInformationProcess(WinNT.HANDLE processHandle,
                                  int processInformationClass,
                                  Pointer processInformation,
                                  int processInformationLength,
                                  IntByReference returnLength);
}
