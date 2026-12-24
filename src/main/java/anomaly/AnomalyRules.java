package anomaly;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

/**
 * Жёсткие границы аномалий: только Верхний мир и только дальше 3000 блоков от центра мира.
 * <p>
 * Не зависит от конфига: настройки могут ужесточить правила, но не отменить их.
 * Проверяется по позиции игрока или точки мира, а не по центру зоны: дрейф и радиус
 * не должны заносить эффекты, звук, частицы или правку блоков в безопасное кольцо.
 */
public final class AnomalyRules {
	/** Ближе этого радиуса от центра мира (0, 0) аномалии не действуют и не видны. */
	public static final double SAFE_RADIUS = 3000.0;

	private AnomalyRules() {
	}

	public static boolean isOverworld(Level level) {
		return level != null && level.dimension() == Level.OVERWORLD;
	}

	public static boolean inSafeZone(double x, double z) {
		return Math.hypot(x, z) <= SAFE_RADIUS;
	}

	public static boolean activePoint(Level level, double x, double z) {
		return isOverworld(level) && !inSafeZone(x, z);
	}

	public static boolean activePlayer(ServerPlayer player) {
		return player != null && activePoint(player.level(), player.getX(), player.getZ());
	}
}
