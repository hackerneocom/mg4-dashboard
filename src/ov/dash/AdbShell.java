package ov.dash;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.zip.CRC32;

/**
 * 最小 adb 客户端：连本机 adbd（127.0.0.1:5555），用 shell 身份跑一条命令。
 *
 * 为什么要这个：车机 ROM 不允许普通 app 走 PackageInstaller（会话能建、commit 也返回成功，
 * 但系统完全不处理），也没有 INSTALL_PACKAGE 的处理者。而 adbd 的 shell 用户带
 * INSTALL_PACKAGES 权限，所以只能借它。协议只实现 CNXN / AUTH / OPEN / WRTE 四个帧。
 */
final class AdbShell {

    private static final String TAG = "OVDASH";

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int VERSION = 0x01000001;
    private static final int MAX_DATA = 256 * 1024;
    private static final int LOCAL_ID = 1;

    /** 不声明 features，adbd 会拒绝裸 shell: 服务。 */
    private static final String CNXN_PAYLOAD = "host::features=shell_v2,cmd\0";

    private AdbShell() {
    }

    private static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    /**
     * 跑一条命令，返回输出（stdout+stderr 混在一起）。连不上/超时抛异常。
     */
    static String exec(Context ctx, String cmd, int timeoutMs) throws Exception {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", 5555), 4000);
            socket.setSoTimeout(8000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            handshake(ctx, in, out);

            write(out, A_OPEN, LOCAL_ID, 0, ("shell:" + cmd + "\0").getBytes("UTF-8"));
            int remoteId = -1;
            for (int i = 0; i < 20 && remoteId < 0; i++) {
                Msg m = read(in);
                if (m == null) {
                    throw new Exception("打开 shell 时连接断开");
                }
                if (m.cmd == A_OKAY) {
                    remoteId = m.arg0;
                } else if (m.cmd == A_CLSE) {
                    throw new Exception("adbd 拒绝 shell");
                }
            }
            if (remoteId < 0) {
                throw new Exception("打开 shell 超时");
            }

            socket.setSoTimeout(timeoutMs);
            StringBuilder sb = new StringBuilder();
            while (true) {
                Msg m = read(in);
                if (m == null) {
                    break;
                }
                if (m.cmd == A_WRTE) {
                    if (m.data != null && m.data.length > 0) {
                        sb.append(new String(m.data, "UTF-8"));
                    }
                    write(out, A_OKAY, m.arg0, LOCAL_ID, null);
                } else if (m.cmd == A_CLSE) {
                    break;
                }
            }
            return sb.toString();
        } finally {
            try {
                socket.close();
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    /**
     * 开 / 关 adbd 的 TCP 监听。跟车机自带无线 adb 的序列一样：
     * sys.usb.config none → service.adb.tcp.port → sys.usb.config adb。
     * 关的时候 port 写 0。返回操作后的实际状态。
     */
    static boolean setTcp(boolean on) {
        /* 三条分开兜：中间一条失败也得把 sys.usb.config 恢复成 adb，
           否则 USB 配置会停在 none */
        try {
            sh("setprop", "sys.usb.config", "none");
        } catch (Throwable t) {
            Log.e(TAG, "adb setTcp(1) fail: " + t);
        }
        try {
            sh("setprop", "service.adb.tcp.port", on ? "5555" : "0");
        } catch (Throwable t) {
            Log.e(TAG, "adb setTcp(2) fail: " + t);
        }
        try {
            sh("setprop", "sys.usb.config", "adb");
        } catch (Throwable t) {
            Log.e(TAG, "adb setTcp(3) fail: " + t);
        }
        for (int i = 0; i < 10; i++) {
            if (reachable() == on) {
                return true;
            }
            try {
                Thread.sleep(500);
            } catch (Throwable ignore) {
                // ignore
            }
        }
        return reachable() == on;
    }

    private static void sh(String... args) throws Exception {
        Process p = Runtime.getRuntime().exec(args);
        int code = p.waitFor();
        Log.e(TAG, "adb: " + String.join(" ", args) + " -> " + code);
    }

    /** 端口通不通，1.5 秒超时。 */
    static boolean reachable() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", 5555), 1500);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    private static void handshake(Context ctx, InputStream in, OutputStream out) throws Exception {
        write(out, A_CNXN, VERSION, MAX_DATA, CNXN_PAYLOAD.getBytes("UTF-8"));
        boolean sentPub = false;
        for (int i = 0; i < 30; i++) {
            Msg m = read(in);
            if (m == null) {
                throw new Exception("握手阶段连接断开");
            }
            if (m.cmd == A_CNXN) {
                return;
            }
            if (m.cmd == A_AUTH) {
                if (m.arg0 == 1) {
                    write(out, A_AUTH, 2, 0, sign(ctx, m.data));
                } else if (m.arg0 == 3) {
                    if (sentPub) {
                        throw new Exception("adbd 要求授权这台电脑，车机上没法点确认");
                    }
                    write(out, A_AUTH, 3, 0, publicKeyBlob(ctx));
                    sentPub = true;
                }
            } else if (m.cmd == A_CLSE) {
                throw new Exception("adbd 拒绝连接");
            }
        }
        throw new Exception("握手没完成");
    }

    /* ---------------- RSA 密钥（首次生成后存 files/adbkey.pk8） ---------------- */

    private static PrivateKey key(Context ctx) throws Exception {
        File f = new File(ctx.getFilesDir(), "adbkey.pk8");
        if (f.exists()) {
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            try {
                int off = 0;
                while (off < b.length) {
                    int n = fis.read(b, off, b.length - off);
                    if (n <= 0) {
                        break;
                    }
                    off += n;
                }
            } finally {
                fis.close();
            }
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(b));
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        PrivateKey k = kpg.generateKeyPair().getPrivate();
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(k.getEncoded());
        } finally {
            fos.close();
        }
        Log.e(TAG, "adb key generated");
        return k;
    }

    private static byte[] sign(Context ctx, byte[] token) throws Exception {
        Signature sig = Signature.getInstance("SHA1withRSA");
        sig.initSign(key(ctx));
        sig.update(token);
        return sig.sign();
    }

    /** adb 的公钥格式：n0inv + n + rr + e，再 base64，尾巴是 " 名字\0"。 */
    private static byte[] publicKeyBlob(Context ctx) throws Exception {
        RSAPrivateCrtKey k = (RSAPrivateCrtKey) key(ctx);
        BigInteger n = k.getModulus();
        BigInteger e = k.getPublicExponent();
        int words = 64;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        int n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32).intValue();
        int[] nw = toLeWords(n, words);
        int[] rr = toLeWords(BigInteger.ONE.shiftLeft(32 * words).mod(n), words);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        writeLeU32(bos, words);
        writeLeU32(bos, n0inv);
        for (int w : nw) {
            writeLeU32(bos, w);
        }
        for (int w : rr) {
            writeLeU32(bos, w);
        }
        writeLeU32(bos, e.intValue());

        byte[] b64 = Base64.encode(bos.toByteArray(), Base64.NO_WRAP);
        byte[] tail = " ovdash\0".getBytes("US-ASCII");
        byte[] out = new byte[b64.length + tail.length];
        System.arraycopy(b64, 0, out, 0, b64.length);
        System.arraycopy(tail, 0, out, b64.length, tail.length);
        return out;
    }

    private static int[] toLeWords(BigInteger v, int words) {
        int[] out = new int[words];
        BigInteger m = v;
        BigInteger mask = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE);
        for (int i = 0; i < words; i++) {
            out[i] = m.and(mask).intValue();
            m = m.shiftRight(32);
        }
        return out;
    }

    private static void writeLeU32(ByteArrayOutputStream bos, int v) {
        bos.write(v & 0xff);
        bos.write((v >> 8) & 0xff);
        bos.write((v >> 16) & 0xff);
        bos.write((v >> 24) & 0xff);
    }

    /* ---------------- 帧读写 ---------------- */

    private static Msg read(InputStream in) throws Exception {
        byte[] head = new byte[24];
        if (!readFully(in, head)) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = buf.getInt();
        m.arg0 = buf.getInt();
        m.arg1 = buf.getInt();
        int len = buf.getInt();
        buf.getInt();
        if ((buf.getInt() ^ m.cmd) != -1) {
            throw new Exception("帧魔数不匹配");
        }
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new Exception("帧长度异常: " + len);
        }
        if (len > 0) {
            m.data = new byte[len];
            if (!readFully(in, m.data)) {
                return null;
            }
        }
        return m;
    }

    private static boolean readFully(InputStream in, byte[] b) throws Exception {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n <= 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static void write(OutputStream out, int cmd, int arg0, int arg1, byte[] data)
            throws Exception {
        int len = data == null ? 0 : data.length;
        CRC32 crc = new CRC32();
        if (data != null) {
            crc.update(data);
        }
        ByteBuffer buf = ByteBuffer.allocate(len + 24).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt((int) crc.getValue());
        buf.putInt(~cmd);
        if (data != null) {
            buf.put(data);
        }
        out.write(buf.array());
        out.flush();
    }
}
