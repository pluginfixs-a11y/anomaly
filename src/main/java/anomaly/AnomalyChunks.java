package anomaly;

import net.minecraft.server.level.ServerLevel;

/**
 * Проверка «чанк полностью загружен» без блокировки.
 * <p>
 * {@code hasChunk} отвечает true и для недостроенного чанка, а следующий {@code getHeight} или
 * {@code getBlockState} тянет полную загрузку и в 26.3 с c2me вешает главный поток
 * (watchdog, кики игроков). {@code getChunkSource().getChunk(x, z, FULL, false)} тоже не
 * подходит: при holder с уровнем тикета не выше 33 (а {@code DRIP_TICKET} даёт ровно 33) он
 * уходит в {@code managedBlock} и ждёт сборки чанка. Поэтому все чтения мира в тике идут через
 * этот гейт: {@code getChunkNow} смотрит только на готовый FULL-чанк и не ждёт ничего.
 */
public final class AnomalyChunks {
	private AnomalyChunks() {
	}

	public static boolean loaded(ServerLevel level, int chunkX, int chunkZ) {
		return level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
	}
}
