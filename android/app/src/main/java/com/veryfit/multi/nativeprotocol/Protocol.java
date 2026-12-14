package com.veryfit.multi.nativeprotocol;

/**
 * JNI shim for libVeryFitMulti.so (IDO protocol stack extracted from the user's own
 * Realme Link install). Package, class and method signatures MUST match exactly,
 * because the native library binds to them by name.
 */
public class Protocol {
    public interface Sink {
        int writeToBle(byte[] data);
        void onJson(byte[] json, int type, int err);
        void onSysEvt(int evt, int type, int a, int b);
        void onLog(String msg);
    }

    private static Protocol instance;
    public static volatile Sink sink;

    static { System.loadLibrary("VeryFitMulti"); }

    private Protocol() {}

    public static synchronized Protocol getInstance() {
        if (instance == null) instance = new Protocol();
        return instance;
    }

    // ---- called from native ----
    public void CallBackJsonData(byte[] b, int type, int err) { Sink s = sink; if (s != null) s.onJson(b, type, err); }
    public void CallBackSysEvt(int e, int t, int a, int b) { Sink s = sink; if (s != null) s.onSysEvt(e, t, a, b); }
    public int CallBackWriteDataToBle(byte[] b) { Sink s = sink; return s != null ? s.writeToBle(b) : -1; }
    public int CallBackWriteDataToSPP(byte[] b) { return CallBackWriteDataToBle(b); }
    public void callProtocolLog(String msg) { Sink s = sink; if (s != null) s.onLog(msg); }

    // ---- native entry points (subset used by this app) ----
    public native int callBackEnable();
    public native boolean getAesEnableStatus();
    public native int setAesEnableStatus(boolean on);
    public native int SetMode(int mode);
    public native int setMtu(int a, int b);
    public native int ReceiveDatafromBle(byte[] data);
    public native int WriteJsonData(byte[] json, int type);
    public native int SysEvtSet(int evt, int type, int a, int b);
    public native int tranDataSendComplete();
    public native int ProtocolLibTimerHandler(int id);
    public native int StartSyncHealthData();
    public native int StopSyncHealthData();
    public native boolean isSyncHealthDataing();
    public native int unBindClearJNIData();
    public native void ProtocolSetLogEnable(boolean on);
}
