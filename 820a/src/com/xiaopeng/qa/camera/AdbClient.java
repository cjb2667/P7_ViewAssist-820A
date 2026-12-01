package com.xiaopeng.qa.camera;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.os.SystemClock;
import android.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/** 820A 本机 ADB 会话。首次配对使用应用私有目录中的随机密钥。 */
public final class AdbClient {
    private static final int CMD_CNXN = 0x4E584E43;
    private static final int CMD_AUTH = 0x48545541;
    private static final int CMD_OPEN = 0x4E45504F;
    private static final int CMD_OKAY = 0x59414B4F;
    private static final int CMD_WRTE = 0x45545257;
    private static final int CMD_CLSE = 0x45534C43;

    private static final int A_VERSION = 0x01000001;
    private static final int MAX_PAYLOAD = 256 * 1024;
    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_PUBKEY = 3;

    /** DigestInfo(SHA1) = 30 21 30 09 06 05 2B 0E 03 02 1A 05 00 04 14 */
    private static final byte[] DI_SHA1 = new byte[]{
            (byte) 0x30, (byte) 0x21, (byte) 0x30, (byte) 0x09, (byte) 0x06, (byte) 0x05,
            (byte) 0x2B, (byte) 0x0E, (byte) 0x03, (byte) 0x02, (byte) 0x1A, (byte) 0x05,
            (byte) 0x00, (byte) 0x04, (byte) 0x14
    };

    private static final Object KEY_LOCK = new Object();
    private final Context context;
    private final String host;
    private final int port;
    private volatile Socket socket;
    private volatile boolean closed;
    private InputStream in;
    private OutputStream out;
    private RSAPrivateCrtKey key;
    private int nextLocalId = 1;

    public AdbClient(Context context) {
        this.context = context.getApplicationContext();
        SharedPreferences prefs = context.getSharedPreferences("cameraassist", 0);
        String configuredHost = prefs.getString("host", "127.0.0.1").trim();
        int configuredPort = prefs.getInt("port", 5555);
        host = configuredHost.isEmpty() ? "127.0.0.1" : configuredHost;
        port = configuredPort >= 1 && configuredPort <= 65535 ? configuredPort : 5555;
    }

    boolean matchesAddress(AdbClient other) {
        return port == other.port && host.equals(other.host);
    }

    String exec(String command) throws IOException {
        if (closed) {
            throw new IOException("ADB 会话已关闭");
        }
        try {
            if (socket == null) {
                connect();
            }
            return execOnConnection(command);
        } catch (IOException e) {
            closeSocket();
            throw e;
        }
    }

    void grantPermissions(Context service) throws IOException {
        if (service.checkSelfPermission("android.permission.CAMERA") != PackageManager.PERMISSION_GRANTED) {
            exec("pm grant " + service.getPackageName() + " android.permission.CAMERA");
        }
        if (!Settings.canDrawOverlays(service)) {
            exec("appops set " + service.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        }
    }

    public void close() {
        closed = true;
        closeSocket();
    }

    private void closeSocket() {
        Socket previous = socket;
        socket = null;
        if (previous != null) {
            try {
                previous.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void connect() throws IOException {
        Socket candidate = new Socket();
        socket = candidate;
        if (closed) {
            throw new IOException("ADB 会话已关闭");
        }
        candidate.connect(new InetSocketAddress(host, port), 5000);
        candidate.setSoTimeout(5000);
        in = candidate.getInputStream();
        out = candidate.getOutputStream();
        sendPacket(out, CMD_CNXN, A_VERSION, MAX_PAYLOAD,
                "host::features=shell_v2,cmd,stat_v2\0".getBytes(StandardCharsets.UTF_8));

        boolean signed = false;
        long pairingUntil = 0;
        try {
            while (!closed) {
                if (pairingUntil != 0) {
                    long remaining = pairingUntil - SystemClock.elapsedRealtime();
                    if (remaining <= 0) {
                        throw new IOException("等待车机 ADB 授权超时");
                    }
                    candidate.setSoTimeout((int) remaining);
                }
                Packet packet = recvPacket(in);
                if (packet.command == CMD_CNXN) {
                    candidate.setSoTimeout(5000);
                    if (!execOnConnection("id").contains("uid=2000")) {
                        throw new IOException("未确认 ADB shell 身份");
                    }
                    return;
                }
                if (packet.command != CMD_AUTH || packet.arg0 != AUTH_TOKEN) {
                    throw new IOException("意外的 ADB 认证响应");
                }
                if (!signed) {
                    sendPacket(out, CMD_AUTH, AUTH_SIGNATURE, 0, signToken(packet.payload));
                    signed = true;
                } else {
                    sendPacket(out, CMD_AUTH, AUTH_PUBKEY, 0, pubkeyPayload());
                    if (pairingUntil == 0) {
                        pairingUntil = SystemClock.elapsedRealtime() + 180_000;
                    }
                }
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("无法使用本机 ADB 密钥", e);
        } catch (Exception e) {
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("ADB 认证失败", e);
        }
        throw new IOException("ADB 会话已关闭");
    }

    private String execOnConnection(String command) throws IOException {
        int localId = nextLocalId++;
        int remoteId = 0;
        sendPacket(out, CMD_OPEN, localId, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (SystemClock.elapsedRealtime() < deadline) {
            Packet packet = recvPacket(in);
            if (packet.arg1 != localId) {
                continue;
            }
            if (packet.command == CMD_OKAY) {
                remoteId = packet.arg0;
            } else if (packet.command == CMD_WRTE) {
                if (response.size() + packet.payload.length > MAX_PAYLOAD) {
                    throw new IOException("ADB 车辆状态输出超出限制");
                }
                response.write(packet.payload, 0, packet.payload.length);
                sendPacket(out, CMD_OKAY, localId, packet.arg0, null);
            } else if (packet.command == CMD_CLSE) {
                sendPacket(out, CMD_CLSE, localId, remoteId, null);
                return response.toString(StandardCharsets.UTF_8.name());
            }
        }
        throw new IOException("ADB 命令超时");
    }

    private RSAPrivateCrtKey privateKey() throws IOException, GeneralSecurityException {
        if (key != null) {
            return key;
        }
        synchronized (KEY_LOCK) {
            AtomicFile file = new AtomicFile(new File(context.getNoBackupFilesDir(), "adb-rsa.pk8"));
            try {
                key = (RSAPrivateCrtKey) KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(file.readFully()));
            } catch (FileNotFoundException e) {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(2048);
                RSAPrivateCrtKey generated = (RSAPrivateCrtKey) generator.generateKeyPair().getPrivate();
                FileOutputStream stream = file.startWrite();
                try {
                    stream.write(generated.getEncoded());
                    file.finishWrite(stream);
                    key = generated;
                } catch (IOException failure) {
                    file.failWrite(stream);
                    throw failure;
                }
            }
            return key;
        }
    }

    private byte[] signToken(byte[] token) throws Exception {
        RSAPrivateCrtKey rsa = privateKey();
        BigInteger n = rsa.getModulus();
        BigInteger d = rsa.getPrivateExponent();
        int k = (n.bitLength() + 7) / 8; // 模长字节数（2048 位 => 256）

        byte[] body = new byte[DI_SHA1.length + token.length];
        System.arraycopy(DI_SHA1, 0, body, 0, DI_SHA1.length);
        System.arraycopy(token, 0, body, DI_SHA1.length, token.length);

        int padLen = k - 3 - body.length;
        if (padLen < 8) throw new IllegalStateException("RSA 密钥过小，无法构造 PKCS#1 v1.5 填充");

        byte[] em = new byte[k];
        em[0] = 0x00;
        em[1] = 0x01;
        for (int i = 2; i < 2 + padLen; i++) em[i] = (byte) 0xFF;
        em[2 + padLen] = 0x00;
        System.arraycopy(body, 0, em, 3 + padLen, body.length);

        BigInteger s = new BigInteger(1, em).modPow(d, n);
        byte[] sb = s.toByteArray();
        byte[] sig = new byte[k];
        if (sb.length > k) {
            System.arraycopy(sb, sb.length - k, sig, 0, k); // 截断高位 0 前缀
        } else {
            System.arraycopy(sb, 0, sig, k - sb.length, sb.length); // 大端左对齐，不翻转
        }
        return sig;
    }

    /**
     * ADB AUTH TYPE=3 PUBKEY 载荷：base64(ADB 公钥 blob) + " 注释" + '\0'。
     * blob 结构（全部小端）：字数(4B) | n0inv(4B) | 模数 N(字数字节) | RR = R² mod N(同长) | e(4B)。
     * 与车友 adb-auth-demo 方案一致：从内置私钥动态推导公钥参数，避免 OpenSSH 格式硬编码
     * 导致“格式错 + 密钥错”双重错误。
     */
    private byte[] pubkeyPayload() throws Exception {
        RSAPrivateCrtKey rsa = privateKey();
        BigInteger n = rsa.getModulus();
        BigInteger e = rsa.getPublicExponent();
        int words = (n.bitLength() + 31) / 32;

        byte[] nb = leFixed(n, words * 4);
        BigInteger r = BigInteger.ONE.shiftLeft(words * 32);
        byte[] rrb = leFixed(r.multiply(r).mod(n), words * 4); // RR = R² mod N

        long n0 = 0;
        for (int i = 3; i >= 0; i--) n0 = (n0 << 8) | (nb[i] & 0xffL);
        BigInteger inv = BigInteger.valueOf(n0).modInverse(BigInteger.ONE.shiftLeft(32));
        long n0inv = (-inv.longValue()) & 0xFFFFFFFFL;

        ByteBuffer bb = ByteBuffer.allocate(8 + nb.length + rrb.length + 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(words);
        bb.putInt((int) n0inv);
        bb.put(nb);
        bb.put(rrb);
        bb.putInt(e.intValue());

        String b64 = Base64.getEncoder().encodeToString(bb.array());
        return (b64 + " cameraassist@xpeng\0").getBytes(StandardCharsets.UTF_8);
    }

    /** 大端整数 -> 定长小端字节。 */
    private static byte[] leFixed(BigInteger v, int bytes) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[bytes];
        for (int i = 0; i < Math.min(be.length, bytes); i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    // ---- 协议消息 ----

    private static final class Packet {
        int command, arg0, arg1;
        byte[] payload;
    }

    private static Packet recvPacket(InputStream in) throws IOException {
        byte[] head = new byte[24];
        readFully(in, head);
        ByteBuffer bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        Packet p = new Packet();
        p.command = bb.getInt();
        p.arg0 = bb.getInt();
        p.arg1 = bb.getInt();
        int len = bb.getInt();
        bb.getInt(); // data_crc32：部分车机 adbd 与标准实现不一致，接收端不校验
        int magic = bb.getInt();
        if (magic != ~p.command || len < 0 || len > MAX_PAYLOAD) {
            throw new IOException("无效的 ADB 消息头");
        }
        p.payload = new byte[len];
        if (len > 0) readFully(in, p.payload);
        return p;
    }

    /** 发一个包：头部 24 字节小端序 command|arg0|arg1|len|crc32|~command，发送端补 data_crc32。 */
    private static void sendPacket(OutputStream out, int command, int arg0, int arg1, byte[] payload)
            throws IOException {
        if (payload == null) payload = new byte[0];
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(payload);
        ByteBuffer bb = ByteBuffer.allocate(24 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(command);
        bb.putInt(arg0);
        bb.putInt(arg1);
        bb.putInt(payload.length);
        bb.putInt((int) crc.getValue());
        bb.putInt(~command);
        if (payload.length > 0) bb.put(payload);
        out.write(bb.array());
        out.flush();
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("ADB 连接被关闭");
            off += n;
        }
    }

}
