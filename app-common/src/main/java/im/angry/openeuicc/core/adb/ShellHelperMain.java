package im.angry.openeuicc.core.adb;

import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Entry point run as the shell user (UID 2000) via wireless debugging:
 *   CLASSPATH=<apk> app_process /system/bin im.angry.openeuicc.core.adb.ShellHelperMain
 *
 * Multi-backend SE transport for UID 2000 (com.android.shell):
 *   1. ITelephony (ServiceManager "phone"): iccOpenLogicalChannel / iccTransmitApduLogicalChannelByPort
 *      Works on Android 12-17 where SELinux blocks shell from direct SE HAL access.
 *   2. Direct OMAPI Binder (ServiceManager "secure_element"): ISecureElementService
 *      Bypasses SEService.bindService ("Unable to find app for caller").
 *   3. Direct AIDL SE HAL (android.hardware.secure_element.ISecureElement/SIMx)
 */
public class ShellHelperMain {
    private static final String ISDR_AID_UPPER = "A0000005591010FFFFFFFF8900000100";
    private static final String HAL_IFACE = "android.hardware.secure_element.ISecureElement";
    private static final String TELEPHONY_IFACE = "com.android.internal.telephony.ITelephony";
    private static final String CHANNEL_REQ_CLASS = "com.android.internal.telephony.IccLogicalChannelRequest";
    private static final String OMAPI_IFACE = "android.se.omapi.ISecureElementService";

    private interface ReaderBackend {
        ChannelHandle open(byte[] aid) throws Exception;
    }

    private interface ChannelHandle {
        byte[] transmit(byte[] apdu) throws Exception;
        void close();
    }

    private static final Map<String, ReaderBackend> readers = new LinkedHashMap<>();
    private static final List<String> readerOrder = new ArrayList<>();
    private static final Map<Integer, ChannelHandle> openChannels = new LinkedHashMap<>();
    private static final List<String> diagNotes = new ArrayList<>();
    private static int nextHandle = 1;

    public static void main(String[] args) throws Exception {
        PrintWriter out = new PrintWriter(System.out, true);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        try {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable t) {
                diagNotes.add("LOOPER:" + formatErr(t));
            }
            try { probeTelephony(); } catch (Throwable t) { diagNotes.add("TEL:" + formatErr(t)); }
            try { probeOmapiBinder(); } catch (Throwable t) { diagNotes.add("OMAPI:" + formatErr(t)); }
            try { probeAidlHal(); } catch (Throwable t) { diagNotes.add("HAL:" + formatErr(t)); }
            try { probeHidlHal(); } catch (Throwable t) { diagNotes.add("HIDL:" + formatErr(t)); }
            if (readers.isEmpty()) {
                out.println("ERR init no readable SE backend (" + String.join("; ", diagNotes) + ")");
                return;
            }
            out.println("READY " + String.join(",", readerOrder));
        } catch (Throwable e) {
            out.println("ERR init " + formatErr(e));
            return;
        }

        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            try {
                String[] parts = line.split(" ");
                switch (parts[0]) {
                    case "PING":
                        out.println("OK PONG");
                        break;
                    case "DIAG":
                        out.println("OK " + String.join(" | ", diagNotes));
                        break;
                    case "OPEN": {
                        if (parts.length < 3) {
                            out.println("ERR OPEN requires <reader> <aidHex>");
                            break;
                        }
                        String key = resolveReaderKey(parts[1]);
                        ReaderBackend backend = key != null ? readers.get(key) : null;
                        if (backend == null) {
                            out.println("ERR no reader " + parts[1] + " (have " + readerOrder + ")");
                            break;
                        }
                        ChannelHandle ch = backend.open(decodeHex(parts[2]));
                        int handle = nextHandle++;
                        openChannels.put(handle, ch);
                        out.println("OK " + handle);
                        break;
                    }
                    case "TX": {
                        if (parts.length < 3) {
                            out.println("ERR TX requires <handle> <apduHex>");
                            break;
                        }
                        int handle = Integer.parseInt(parts[1]);
                        ChannelHandle ch = openChannels.get(handle);
                        if (ch == null) {
                            out.println("ERR invalid handle " + handle);
                            break;
                        }
                        byte[] resp = ch.transmit(decodeHex(parts[2]));
                        out.println("OK " + encodeHex(resp));
                        break;
                    }
                    case "CLOSE": {
                        if (parts.length >= 2) {
                            int handle = Integer.parseInt(parts[1]);
                            ChannelHandle ch = openChannels.remove(handle);
                            if (ch != null) {
                                try { ch.close(); } catch (Throwable ignored) {}
                            }
                        }
                        out.println("OK");
                        break;
                    }
                    case "EXIT":
                        for (ChannelHandle ch : openChannels.values()) {
                            try { ch.close(); } catch (Throwable ignored) {}
                        }
                        openChannels.clear();
                        out.println("OK");
                        return;
                    default:
                        out.println("ERR unknown command " + parts[0]);
                }
            } catch (Throwable e) {
                out.println("ERR " + formatErr(e));
            }
            out.flush();
        }
    }

    private static String resolveReaderKey(String token) {
        if (readers.containsKey(token)) return token;
        String upper = token.toUpperCase(Locale.ROOT);
        if (readers.containsKey(upper)) return upper;
        if (readers.containsKey("HAL:" + upper)) return "HAL:" + upper;
        if (readers.containsKey("OMAPI:" + upper)) return "OMAPI:" + upper;
        try {
            int idx = Integer.parseInt(token) - 1;
            if (idx >= 0 && idx < readerOrder.size()) return readerOrder.get(idx);
        } catch (NumberFormatException ignored) {}
        return null;
    }

    private static void addReader(String key, ReaderBackend backend) {
        if (!readers.containsKey(key)) {
            readers.put(key, backend);
            readerOrder.add(key);
        }
    }

    private static IBinder getService(String name) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        return (IBinder) sm.getMethod("getService", String.class).invoke(null, name);
    }

    private static Object asInterface(String ifaceName, IBinder binder) throws Exception {
        return Class.forName(ifaceName + "$Stub")
                .getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
    }

    // Backend 1: ITelephony (ServiceManager "phone")
    private static void probeTelephony() {
        try {
            IBinder binder = getService("phone");
            if (binder == null) {
                diagNotes.add("TEL:no phone service");
                return;
            }
            Class<?> api = Class.forName(TELEPHONY_IFACE);
            Object phone = asInterface(TELEPHONY_IFACE, binder);
            if (phone == null) {
                diagNotes.add("TEL:asInterface null");
                return;
            }
            Class<?> reqClass = null;
            try {
                reqClass = Class.forName(CHANNEL_REQ_CLASS);
                api.getMethod("iccOpenLogicalChannel", reqClass);
                api.getMethod("iccCloseLogicalChannel", reqClass);
                api.getMethod("iccTransmitApduLogicalChannelByPort",
                        int.class, int.class, int.class, int.class, int.class,
                        int.class, int.class, int.class, String.class);
            } catch (Throwable t) {
                reqClass = null;
                diagNotes.add("TEL:modernApi=" + formatErr(t));
            }
            if (reqClass == null) return;

            final Class<?> finalApi = api;
            final Class<?> finalReqClass = reqClass;
            final Object finalPhone = phone;
            List<int[]> slotPorts = new ArrayList<>();
            try {
                Object[] slots = (Object[]) api.getMethod("getUiccSlotsInfo", String.class)
                        .invoke(phone, "com.android.shell");
                if (slots != null) {
                    for (int s = 0; s < slots.length && s < 8; s++) {
                        Object info = slots[s];
                        if (info == null) continue;
                        int state = (Integer) info.getClass().getMethod("getCardStateInfo").invoke(info);
                        if (state != 2) continue;
                        Collection<?> ports = (Collection<?>) info.getClass().getMethod("getPorts").invoke(info);
                        if (ports != null && !ports.isEmpty()) {
                            for (Object port : ports) {
                                boolean active = (Boolean) port.getClass().getMethod("isActive").invoke(port);
                                if (!active) continue;
                                int pIdx = (Integer) port.getClass().getMethod("getPortIndex").invoke(port);
                                slotPorts.add(new int[]{s, pIdx});
                            }
                        } else {
                            slotPorts.add(new int[]{s, 0});
                        }
                    }
                }
            } catch (Throwable t) {
                diagNotes.add("TEL:slotsInfo=" + formatErr(t));
            }
            if (slotPorts.isEmpty()) {
                slotPorts.add(new int[]{0, 0});
                slotPorts.add(new int[]{1, 0});
            }
            for (int[] sp : slotPorts) {
                final int slot = sp[0];
                final int port = sp[1];
                String key = "TEL:" + slot + "." + port;
                addReader(key, aid -> openTelephonyChannel(finalPhone, finalApi, finalReqClass, slot, port, aid));
            }
            diagNotes.add("TEL:ok(" + slotPorts.size() + ")");
        } catch (Throwable t) {
            diagNotes.add("TEL:" + formatErr(t));
        }
    }

    private static ChannelHandle openTelephonyChannel(
            Object phone, Class<?> api, Class<?> reqClass, int slot, int port, byte[] aid) throws Exception {
        final Binder token = new Binder();
        String aidUpper = encodeHex(aid);
        String[] candidates = ISDR_AID_UPPER.equals(aidUpper)
                ? new String[]{aidUpper.toLowerCase(Locale.ROOT), aidUpper}
                : new String[]{aidUpper};

        int openedChannel = -1;
        Throwable lastErr = null;
        for (String aidStr : candidates) {
            try {
                Object req = buildTelephonyRequest(reqClass, slot, port, token);
                reqClass.getField("aid").set(req, aidStr);
                reqClass.getField("p2").setInt(req, 0);
                Object res = api.getMethod("iccOpenLogicalChannel", reqClass).invoke(phone, req);
                if (res == null) throw new IllegalStateException("null IccOpenLogicalChannelResponse");
                int status = (Integer) res.getClass().getMethod("getStatus").invoke(res);
                int ch = (Integer) res.getClass().getMethod("getChannel").invoke(res);
                if (status == 1 && ch > 0) {
                    openedChannel = ch;
                    break;
                }
                lastErr = new IllegalStateException("status=" + status + " ch=" + ch);
            } catch (Throwable t) {
                lastErr = unwrap(t);
            }
        }
        if (openedChannel <= 0) {
            throw new IllegalStateException("TEL open failed: " + (lastErr != null ? formatErr(lastErr) : "unknown"));
        }

        final int chNum = openedChannel;
        final Method txMethod = api.getMethod("iccTransmitApduLogicalChannelByPort",
                int.class, int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, String.class);
        final Method closeMethod = api.getMethod("iccCloseLogicalChannel", reqClass);

        return new ChannelHandle() {
            private boolean closed = false;

            @Override
            public byte[] transmit(byte[] apdu) throws Exception {
                if (closed) throw new IllegalStateException("channel closed");
                if (apdu == null || apdu.length < 4) throw new IllegalArgumentException("short APDU");
                int cla = apdu[0] & 0xFC;
                int ins = apdu[1] & 0xFF;
                int p1 = apdu[2] & 0xFF;
                int p2 = apdu[3] & 0xFF;
                int p3 = 0;
                String dataHex = "";
                if (apdu.length == 5) {
                    p3 = apdu[4] & 0xFF;
                } else if (apdu.length > 5) {
                    int lc = apdu[4] & 0xFF;
                    p3 = lc;
                    int dataLen = Math.min(lc, apdu.length - 5);
                    dataHex = encodeHexRange(apdu, 5, dataLen);
                }
                final String finalDataHex = dataHex;
                byte[] resp = rawTx(cla, ins, p1, p2, p3, finalDataHex);
                return handleContinuation(resp,
                        (le) -> rawTx(cla, ins, p1, p2, le, finalDataHex),
                        (le) -> rawTx(cla, 0xC0, 0, 0, le, ""));
            }

            private byte[] rawTx(int cla, int ins, int p1, int p2, int p3, String dataHex) throws Exception {
                String hex = (String) txMethod.invoke(phone, slot, port, chNum, cla, ins, p1, p2, p3, dataHex);
                if (hex == null || hex.length() < 4 || (hex.length() & 1) != 0) {
                    throw new IllegalStateException("invalid telephony APDU response: " + hex);
                }
                return decodeHex(hex);
            }

            @Override
            public void close() {
                if (closed) return;
                closed = true;
                try {
                    Object req = buildTelephonyRequest(reqClass, slot, port, token);
                    reqClass.getField("channel").setInt(req, chNum);
                    closeMethod.invoke(phone, req);
                } catch (Throwable ignored) {}
            }
        };
    }

    private static Object buildTelephonyRequest(Class<?> reqClass, int slot, int port, Binder token) throws Exception {
        Object req = reqClass.getConstructor().newInstance();
        reqClass.getField("subId").setInt(req, -1);
        reqClass.getField("slotIndex").setInt(req, slot);
        reqClass.getField("portIndex").setInt(req, port);
        reqClass.getField("callingPackage").set(req, "com.android.shell");
        reqClass.getField("binder").set(req, token);
        return req;
    }

    // Backend 2: Direct OMAPI Binder (ServiceManager "secure_element")
    private static void probeOmapiBinder() {
        try {
            IBinder binder = getService("secure_element");
            if (binder == null) {
                diagNotes.add("OMAPI:no service");
                return;
            }
            Class<?> svcApi = Class.forName(OMAPI_IFACE);
            Object svc = asInterface(OMAPI_IFACE, binder);
            if (svc == null) {
                diagNotes.add("OMAPI:asInterface null");
                return;
            }
            String[] names = (String[]) svcApi.getMethod("getReaders").invoke(svc);
            if (names == null || names.length == 0) {
                diagNotes.add("OMAPI:0 readers");
                return;
            }
            Class<?> readerApi = Class.forName("android.se.omapi.ISecureElementReader");
            Class<?> sessionApi = Class.forName("android.se.omapi.ISecureElementSession");
            Class<?> channelApi = Class.forName("android.se.omapi.ISecureElementChannel");
            Class<?> listenerApi = Class.forName("android.se.omapi.ISecureElementListener");
            Method getReader = svcApi.getMethod("getReader", String.class);

            int added = 0;
            for (String name : names) {
                if (name == null || !name.toUpperCase(Locale.ROOT).startsWith("SIM")) continue;
                final Object reader = getReader.invoke(svc, name);
                if (reader == null) continue;
                addReader("OMAPI:" + name.toUpperCase(Locale.ROOT), aid -> {
                    final Object session = readerApi.getMethod("openSession").invoke(reader);
                    if (session == null) throw new IllegalStateException("OMAPI openSession null");
                    final Binder listenerBinder = new Binder();
                    Object listener = Proxy.newProxyInstance(
                            listenerApi.getClassLoader(),
                            new Class<?>[]{listenerApi},
                            new InvocationHandler() {
                                @Override
                                public Object invoke(Object proxy, Method method, Object[] args) {
                                    if ("asBinder".equals(method.getName())) return listenerBinder;
                                    return null;
                                }
                            });
                    final Object channel;
                    try {
                        channel = sessionApi
                                .getMethod("openLogicalChannel", byte[].class, byte.class, listenerApi)
                                .invoke(session, aid, (byte) 0, listener);
                    } catch (Throwable t) {
                        try { sessionApi.getMethod("close").invoke(session); } catch (Throwable ignored) {}
                        throw new IllegalStateException("OMAPI openLogicalChannel: " + formatErr(t), t);
                    }
                    if (channel == null) {
                        try { sessionApi.getMethod("close").invoke(session); } catch (Throwable ignored) {}
                        throw new IllegalStateException("OMAPI channel null");
                    }
                    final Method tx = channelApi.getMethod("transmit", byte[].class);
                    return new ChannelHandle() {
                        @Override
                        public byte[] transmit(byte[] apdu) throws Exception {
                            byte[] norm = apdu.clone();
                            norm[0] = (byte) (norm[0] & 0xFC);
                            return (byte[]) tx.invoke(channel, (Object) norm);
                        }

                        @Override
                        public void close() {
                            try { channelApi.getMethod("close").invoke(channel); } catch (Throwable ignored) {}
                            try { sessionApi.getMethod("close").invoke(session); } catch (Throwable ignored) {}
                        }
                    };
                });
                added++;
            }
            diagNotes.add("OMAPI:ok(" + added + ")");
        } catch (Throwable t) {
            diagNotes.add("OMAPI:" + formatErr(t));
        }
    }

    // Backend 3: Direct AIDL SE HAL
    private static void probeAidlHal() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            String[] services = (String[]) sm.getMethod("listServices").invoke(null);
            List<String> instances = new ArrayList<>();
            String prefix = HAL_IFACE + "/";
            if (services != null) {
                for (String s : services) {
                    if (s != null && s.startsWith(prefix)) instances.add(s.substring(prefix.length()));
                }
            }
            if (instances.isEmpty()) {
                diagNotes.add("HAL:none");
                return;
            }
            final Class<?> halApi = Class.forName(HAL_IFACE);
            int added = 0;
            for (String instance : instances) {
                IBinder binder = getService(prefix + instance);
                if (binder == null) continue;
                final Object hal = asInterface(HAL_IFACE, binder);
                if (hal == null) continue;
                addReader("HAL:" + instance.toUpperCase(Locale.ROOT), aid -> {
                    Object response = halApi
                            .getMethod("openLogicalChannel", byte[].class, byte.class)
                            .invoke(hal, aid, (byte) 0);
                    final int chNum = response.getClass().getField("channelNumber").getInt(response);
                    if (chNum <= 0) throw new IllegalStateException("HAL openLogicalChannel=" + chNum);
                    final Method tx = halApi.getMethod("transmit", byte[].class);
                    return new ChannelHandle() {
                        @Override
                        public byte[] transmit(byte[] apdu) throws Exception {
                            byte[] framed = applyChannelBits(apdu.clone(), chNum);
                            byte[] resp = (byte[]) tx.invoke(hal, (Object) framed);
                            return handleContinuation(resp,
                                    (le) -> {
                                        byte[] retry = framed.clone();
                                        retry[retry.length - 1] = (byte) le;
                                        return (byte[]) tx.invoke(hal, (Object) retry);
                                    },
                                    (le) -> {
                                        byte[] getResp = applyChannelBits(
                                                new byte[]{(byte) (apdu[0] & 0xFC), (byte) 0xC0, 0, 0, (byte) le},
                                                chNum);
                                        return (byte[]) tx.invoke(hal, (Object) getResp);
                                    });
                        }

                        @Override
                        public void close() {
                            try {
                                halApi.getMethod("closeChannel", byte.class).invoke(hal, (byte) chNum);
                            } catch (Throwable ignored) {}
                        }
                    };
                });
                added++;
            }
            diagNotes.add("HAL:ok(" + added + ")");
        } catch (Throwable t) {
            diagNotes.add("HAL:" + formatErr(t));
        }
    }


    // Backend 4: HIDL SE HAL (android.hardware.secure_element.V1_0.ISecureElement via com.android.se APK, per 8bercue)
    private static void probeHidlHal() {
        try {
            java.lang.Process p = new ProcessBuilder("/system/bin/pm", "path", "com.android.se").start();
            String apkPath = null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = br.readLine();
                if (line != null && line.startsWith("package:")) {
                    apkPath = line.substring(8).trim();
                }
            }
            p.waitFor();
            if (apkPath == null || apkPath.isEmpty()) {
                diagNotes.add("HIDL:no com.android.se");
                return;
            }
            ClassLoader loader = new dalvik.system.PathClassLoader(apkPath, ShellHelperMain.class.getClassLoader());
            String iface = "android.hardware.secure_element.V1_0.ISecureElement";
            final Class<?> api = Class.forName(iface, true, loader);
            final Class<?> cbClass = Class.forName(iface + "$openLogicalChannelCallback", true, loader);
            final Method getService = api.getMethod("getService", String.class, boolean.class);
            final Method openMethod = api.getMethod("openLogicalChannel", ArrayList.class, byte.class, cbClass);
            final Method txMethod = api.getMethod("transmit", ArrayList.class);
            final Method closeMethod = api.getMethod("closeChannel", byte.class);

            // Do NOT call VintfObject.report(): in app_process it crashes with
            // NullPointerException (ActivityThread.getInstrumentation() on null)
            // on Honor / Android 17 and kills the helper before READY.
            List<String> instances = new ArrayList<>();
            instances.add("SIM1");
            instances.add("SIM2");
            instances.add("eSE1");
            instances.add("SIM3");
            int added = 0;
            for (String inst : instances) {
                Object hal = null;
                try {
                    hal = getService.invoke(null, inst, false);
                } catch (Throwable ignored) {}
                if (hal == null) continue;
                final Object finalHal = hal;
                addReader("HIDL:" + inst.toUpperCase(Locale.ROOT), aid -> {
                    final int[] status = {-1};
                    final int[] chNum = {-1};
                    Object cb = Proxy.newProxyInstance(
                            cbClass.getClassLoader(),
                            new Class<?>[]{cbClass},
                            (proxy, method, args) -> {
                                if ("onValues".equals(method.getName()) && args != null && args.length == 2) {
                                    chNum[0] = ((Number) args[0].getClass().getField("channelNumber").get(args[0])).intValue();
                                    status[0] = ((Number) args[1]).intValue();
                                }
                                return null;
                            });
                    openMethod.invoke(finalHal, toByteList(aid), (byte) 0, cb);
                    if (status[0] != 0 || chNum[0] <= 0) {
                        throw new IllegalStateException("HIDL open status=" + status[0] + " ch=" + chNum[0]);
                    }
                    final int ch = chNum[0];
                    return new ChannelHandle() {
                        @Override
                        public byte[] transmit(byte[] apdu) throws Exception {
                            byte[] framed = applyChannelBits(apdu.clone(), ch);
                            byte[] resp = fromByteList(txMethod.invoke(finalHal, toByteList(framed)));
                            return handleContinuation(resp,
                                    (le) -> {
                                        byte[] retry = framed.clone();
                                        retry[retry.length - 1] = (byte) le;
                                        return fromByteList(txMethod.invoke(finalHal, toByteList(retry)));
                                    },
                                    (le) -> {
                                        byte[] gr = applyChannelBits(
                                                new byte[]{(byte) (apdu[0] & 0xFC), (byte) 0xC0, 0, 0, (byte) le}, ch);
                                        return fromByteList(txMethod.invoke(finalHal, toByteList(gr)));
                                    });
                        }

                        @Override
                        public void close() {
                            try { closeMethod.invoke(finalHal, (byte) ch); } catch (Throwable ignored) {}
                        }
                    };
                });
                added++;
            }
            diagNotes.add("HIDL:ok(" + added + ")");
        } catch (Throwable t) {
            diagNotes.add("HIDL:" + formatErr(t));
        }
    }

    private static ArrayList<Byte> toByteList(byte[] bytes) {
        ArrayList<Byte> list = new ArrayList<>(bytes.length);
        for (byte b : bytes) list.add(b);
        return list;
    }

    private static byte[] fromByteList(Object val) {
        if (!(val instanceof List<?>)) throw new IllegalStateException("HIDL non-list response");
        List<?> list = (List<?>) val;
        byte[] out = new byte[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = ((Number) list.get(i)).byteValue();
        return out;
    }

    private interface LeCall {
        byte[] call(int le) throws Exception;
    }

    private static byte[] handleContinuation(byte[] firstResp, LeCall retryWithLe, LeCall getResponse) throws Exception {
        byte[] resp = firstResp;
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        for (int i = 0; i < 32 && resp != null && resp.length >= 2; i++) {
            int sw1 = resp[resp.length - 2] & 0xFF;
            int sw2 = resp[resp.length - 1] & 0xFF;
            if (sw1 == 0x6C && resp.length == 2) {
                resp = retryWithLe.call(sw2);
                continue;
            }
            if (sw1 == 0x61) {
                if (resp.length > 2) acc.write(resp, 0, resp.length - 2);
                resp = getResponse.call(sw2);
                continue;
            }
            if (acc.size() > 0) {
                acc.write(resp, 0, resp.length);
                return acc.toByteArray();
            }
            return resp;
        }
        if (acc.size() > 0 && resp != null) {
            acc.write(resp, 0, resp.length);
            return acc.toByteArray();
        }
        return resp != null ? resp : new byte[0];
    }

    private static byte[] applyChannelBits(byte[] apdu, int channel) {
        if (channel < 4) {
            apdu[0] = (byte) ((apdu[0] & 0xBC) | channel);
        } else {
            apdu[0] = (byte) ((apdu[0] & 0xB0) | 0x40 | (channel - 4));
        }
        return apdu;
    }

    private static Throwable unwrap(Throwable e) {
        while (e instanceof InvocationTargetException
                && ((InvocationTargetException) e).getTargetException() != null) {
            e = ((InvocationTargetException) e).getTargetException();
        }
        return e;
    }

    private static String formatErr(Throwable e) {
        Throwable u = unwrap(e);
        String msg = u.getMessage();
        return u.getClass().getSimpleName() + (msg != null ? ": " + msg : "");
    }

    private static byte[] decodeHex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String encodeHex(byte[] bytes) {
        return encodeHexRange(bytes, 0, bytes.length);
    }

    private static String encodeHexRange(byte[] bytes, int offset, int len) {
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = offset; i < offset + len; i++) {
            sb.append(String.format(Locale.ROOT, "%02X", bytes[i] & 0xFF));
        }
        return sb.toString();
    }
}
