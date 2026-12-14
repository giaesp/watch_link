package com.veryfit.multi.nativeprotocol;

public class ProtocolSetCmd {
    private static ProtocolSetCmd instance;
    private ProtocolSetCmd() { Protocol.getInstance(); /* ensures lib is loaded */ }
    public static synchronized ProtocolSetCmd getInstance() {
        if (instance == null) instance = new ProtocolSetCmd();
        return instance;
    }
    public native int ProtocolSetCallEvt(byte[] name, byte[] number);
    public native int ProtocolStopCallEvt();
    public native int ProtocolSetNoticeEvt(int type, byte[] name, byte[] number, byte[] content);
}
