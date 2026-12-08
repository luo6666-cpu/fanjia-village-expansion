package net.mca.server;

import net.mca.MCA;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 后台命令桥（开发/排查用）。
 *
 * <p>目的：不抢鼠标键盘、不切窗口，也能对游戏执行命令并拿到结果。
 *
 * <p>工作方式：
 * <ol>
 *   <li>目录里**没有** {@code enable.flag} 时，这个类什么都不做（普通玩家完全无感）；</li>
 *   <li>有 flag 时，每 20 tick 检查一次 {@code cmd.txt}：读出所有行 → 以**服务端控制台**身份执行
 *       （权限 4，输出直接进 {@code logs/latest.log}）→ 结果追加到 {@code out.txt} → 删掉 cmd.txt。</li>
 * </ol>
 *
 * <p>默认目录：{@code <游戏目录>/mca-bridge}，可用系统属性 {@code mca.bridge.dir} 覆盖。
 */
public final class DevBridge {
    /** chs.81：cmd.txt 单次最多读多少行/多少字节（原来无上限，一个超大文件会把主线程卡住）。 */
    private static final long MAX_CMD_BYTES = 64 * 1024;
    /** chs.81：out.txt 超过这个体积就滚动重写一次（原来只增不减）。 */
    private static final long MAX_OUT_BYTES = 1024 * 1024;

    private DevBridge() {
    }

    private static Path dir() {
        String override = System.getProperty("mca.bridge.dir");
        if (override != null && !override.isBlank()) {
            return Paths.get(override);
        }
        return Paths.get("mca-bridge");
    }

    private static long lastCheck = -1;

    /** 每 20 tick 调一次（由 ForgeBusEvents 的 ServerTickEvent 驱动）。 */
    public static void tick(MinecraftServer server) {
        if (server == null || server.getTicks() % 20 != 0 || server.getTicks() == lastCheck) {
            return;
        }
        // chs.81：出厂包自带这条通道，等于"能往游戏目录写文件的进程/玩家 = 服务端控制台权限"。
        // 给服主一个不用碰文件的硬开关：启动参数加 -Dmca.bridge.disabled=true 即彻底停用。
        if (Boolean.getBoolean("mca.bridge.disabled")) {
            return;
        }
        lastCheck = server.getTicks();
        try {
            Path dir = dir();
            if (!Files.isRegularFile(dir.resolve("enable.flag"))) {
                return;
            }
            Path cmdFile = dir.resolve("cmd.txt");
            if (!Files.isRegularFile(cmdFile)) {
                return;
            }
            if (Files.size(cmdFile) > MAX_CMD_BYTES) {
                MCA.LOGGER.warn("[MCA/Bridge] cmd.txt 超过 {} 字节，已拒绝执行（防止把主线程卡死）", MAX_CMD_BYTES);
                Files.deleteIfExists(cmdFile);
                append(dir.resolve("out.txt"), "[" + LocalTime.now() + "] cmd.txt 过大，已忽略");
                return;
            }
            List<String> lines = new ArrayList<>(Files.readAllLines(cmdFile, StandardCharsets.UTF_8));
            Files.deleteIfExists(cmdFile);
            for (String line : lines) {
                String command = line.trim();
                if (command.isEmpty() || command.startsWith("#")) {
                    continue;
                }
                String result = execute(server, command);
                append(dir.resolve("out.txt"), "[" + LocalTime.now() + "] /" + command + " -> " + result);
            }
        } catch (Throwable t) {
            MCA.LOGGER.warn("[MCA/Bridge] 后台命令桥出错：{}", t.toString());
        }
    }

    private static String execute(MinecraftServer server, String command) {
        try {
            int result = server.getCommandManager().executeWithPrefix(server.getCommandSource(), command);
            // 命令的反馈（比如 data get 的内容）会跟着服务端控制台进 logs/latest.log
            return "ok(" + result + ")";
        } catch (Throwable t) {
            return "err: " + t;
        }
    }

    private static void append(Path file, String line) {
        try {
            // chs.81：out.txt 原来只追加不清理，长期开着会无限增长
            if (Files.isRegularFile(file) && Files.size(file) > MAX_OUT_BYTES) {
                List<String> tail = Files.readAllLines(file, StandardCharsets.UTF_8);
                int keep = Math.max(0, tail.size() - 500);
                Files.write(file, tail.subList(keep, tail.size()), StandardCharsets.UTF_8);
            }
            Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }
}
