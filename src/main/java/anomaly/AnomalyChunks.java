package anomaly;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Проверка «чанк полностью загружен» без блокировки.
 * <p>
 * {@code hasChunk} отвечает true и для недостроенного чанка, а следующий {@code getHeight} или
 * {@code getBlockState} тянет полную загрузку и в 26.3 с c2me вешает главный поток
 * (watchdog, кики игроков). Поэтому все чтения мира в тике идут через этот гейт.
 */
public final class AnomalyChunks {
	private AnomalyChunks() {
	}

	public static boolean loaded(ServerLevel level, int chunkX, int chunkZ) {
		ChunkAccess chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
		return chunk != null;
	}
}
