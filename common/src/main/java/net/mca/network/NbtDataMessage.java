package net.mca.network;

import net.mca.cobalt.network.Message;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;

import java.io.*;

public abstract class NbtDataMessage implements Message {
    @Serial
    private static final long serialVersionUID = 3409849549326097419L;

    /** 压缩后的 NBT 包最大字节数。超过就拒绝（原来无上限，单包即可 OOM）。 */
    private static final int MAX_COMPRESSED_BYTES = 4 * 1024 * 1024;
    /** 解压后的最大字节数，防 gzip 炸弹。 */
    private static final long MAX_DECOMPRESSED_BYTES = 64L * 1024 * 1024;

    private final Data data;

    public NbtDataMessage(NbtCompound data) {
        this.data = new Data(data);
    }

    public NbtCompound getData() {
        return data.nbt;
    }

    private static final class Data implements Serializable {
        @Serial
        private static final long serialVersionUID = 5728742776742369248L;

        transient NbtCompound nbt;

        Data(NbtCompound nbt) {
            this.nbt = nbt;
        }

        // chs.160 修复（实测：蓝图界面一直"加载中"）：
        // 服务端 GetVillageRequest 抛 "Payload may not be larger than 1048576 bytes" ——
        // 村庄数据随人口增长（好感度表/选举分数表/建筑列表）超过 1 MB 的 Forge 自定义包上限。
        // 这里把 NBT 先 gzip 压缩再发（UUID 字符串重复度极高，通常能压到原来的 1/5~1/10）。
        @Serial
        private void writeObject(ObjectOutputStream out) throws IOException {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            try (java.io.DataOutputStream data = new java.io.DataOutputStream(
                    new java.util.zip.GZIPOutputStream(buffer))) {
                NbtIo.write(nbt, data);
            }
            byte[] bytes = buffer.toByteArray();
            out.writeInt(bytes.length);
            out.write(bytes);
        }

        @Serial
        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            int length = in.readInt();
            // 修复（崩服）：原来直接 new byte[length] —— length 完全由对端决定，
            // 一个 0x7FFFFFFF 的长度前缀就是一次 2GB 分配，OutOfMemoryError 打在 netty/主线程上，整服挂掉。
            // ObjectInputFilter 管不到这段手写分配，必须自己限。村庄数据 gzip 后远小于 1MB。
            if (length < 0 || length > MAX_COMPRESSED_BYTES) {
                throw new IOException("MCA NBT payload length out of range: " + length);
            }
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            // 解压同样要限：1MB 的 gzip 炸弹能解出 GB 级数据，一样吃光堆。
            try (java.io.DataInputStream data = new java.io.DataInputStream(
                    new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes)) {
                        private long read;

                        @Override
                        public int read(byte[] b, int off, int len) throws IOException {
                            int n = super.read(b, off, len);
                            if (n > 0) {
                                read += n;
                                if (read > MAX_DECOMPRESSED_BYTES) {
                                    throw new IOException("MCA NBT payload exceeds " + MAX_DECOMPRESSED_BYTES + " bytes after decompression");
                                }
                            }
                            return n;
                        }
                    })) {
                nbt = NbtIo.read(data);
            }
        }
    }
}
