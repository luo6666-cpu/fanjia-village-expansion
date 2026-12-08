package net.mca.cobalt.network;

import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.*;

public interface Message extends Serializable {
    /**
     * 反序列化过滤器（chs.81）。
     *
     * <p>原实现直接 {@code new ObjectInputStream(...).readObject()} 且没有 {@link ObjectInputFilter}：
     * 任何客户端都能往这个通道里塞**任意可序列化类**，服务端会在 netty/主线程上把它实例化
     * （反序列化攻击面），并且随后的 {@code (Message)} 强转还会抛 {@code ClassCastException}。
     *
     * <p>这里只放行模组自己的消息类型和它们真正会用到的 JDK 类型（String/集合/UUID/枚举…）。
     * 新增消息类只要在 {@code net.mca} 下就自动允许；如果以后有消息要携带 MC 类型，必须把它加到白名单里。
     */
    ObjectInputFilter FILTER = info -> {
        if (info.depth() > 32 || info.references() > 100_000 || info.arrayLength() > 1_000_000) {
            return ObjectInputFilter.Status.REJECTED;
        }
        Class<?> type = info.serialClass();
        if (type == null) {
            return ObjectInputFilter.Status.UNDECIDED;
        }
        return allowed(type) ? ObjectInputFilter.Status.ALLOWED : ObjectInputFilter.Status.REJECTED;
    };

    private static boolean allowed(Class<?> type) {
        if (type.isArray()) {
            Class<?> component = type.getComponentType();
            return component.isPrimitive() || allowed(component);
        }
        String name = type.getName();
        return name.startsWith("net.mca.")
                || name.startsWith("java.lang.")
                || name.startsWith("java.util.")
                || name.startsWith("java.time.")
                || name.startsWith("java.math.");
    }

    static Message decode(PacketByteBuf b) {
        byte[] data = new byte[b.readableBytes()];
        b.readBytes(data);

        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(data))) {
            ois.setObjectInputFilter(FILTER);
            Object decoded = ois.readObject();
            if (decoded instanceof Message message) {
                return message;
            }
            throw new IOException("收到的对象不是 MCA 网络消息：" + decoded.getClass().getName());
        } catch (IOException | ClassNotFoundException e) {
            throw new RuntimeException("SneakyThrows", e);
        }
    }

    default void encode(PacketByteBuf b) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();

        try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(this);
        } catch (IOException e) {
            throw new RuntimeException("SneakyThrows", e);
        }

        b.writeBytes(baos.toByteArray());
    }

    default void receive() {
        // N/A
    }

    default void receive(ServerPlayerEntity player) {
        // N/A
    }
}
