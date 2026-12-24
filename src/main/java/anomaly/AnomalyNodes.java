package anomaly;

import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Prediction;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Рейды в аномалии: то, ради чего в неё вообще идут.
 * <p>
 * Три узла, которые появляются лениво — когда игрок впервые подошёл к точке узлов ближе 96 блоков
 * или к ядру ближе 256 (никакой генерации чанков ради этого):
 * <ul>
 *   <li><b>кладовая</b> — сундук с лутом по классу зоны; восстанавливается, пока зона жива;</li>
 *   <li><b>алтарь</b> — обмен 15 уровней опыта на редкое, но остаток растёт на 1.5–3 ч;</li>
 *   <li><b>три якоря</b> — снёс все три, зона схлопывается: волна мобов, взрыв и награда из кладовой.</li>
 * </ul>
 * Позиции узлов фиксируются при постановке и живут в файле поля: зона может уехать, узлы остаются
 * там, где игрок их нашёл. Текст в UI не выводится, только звук, частицы и предметы.
 */
public final class AnomalyNodes {
	/** Насколько близко к ядру должен подойти игрок, чтобы узлы появились. */
	private static final double REACH = 96.0;
	/** Запас вокруг узлов: они стоят до 100 блоков от ядра, игрок не обязан идти в центр. */
	private static final double NODE_SPREAD = 160.0;
	/** Кладовая восстанавливается через 25 минут, и только если рядом никого не было. */
	private static final long CACHE_RESTORE_MS = 25L * 60_000L;
	/** Радиус «рядом»: у сундука не отсидеться за границей мелкой зоны (r=100 — это 10 секунд ходьбы). */
	private static final double CACHE_CLEAR = 64.0;
	/** Сколько раз кладовая наполняется за жизнь зоны: ферма у сундука не должна кормить вечно. */
	private static final int CACHE_MAX_RESTORES = 3;
	/** Сколько уровней стоит один обмен на алтаре. */
	private static final int ALTAR_LEVELS = 15;
	private static final long ALTAR_COOLDOWN_MS = 1500L;
	/** Обменов на зону: «риск как валюта» не должен превращаться в станок. */
	private static final int ALTAR_MAX_TRADES = 3;
	/** Максимальная плата за обмен, часы остатка: под потолком должно оставаться место на неё. */
	private static final double PAY_MAX = 3.0;

	/** Последний обмен на алтаре: только чтобы двойной клик не съел уровни дважды. Карта не растёт бесконечно. */
	private static final java.util.Map<java.util.UUID, Long> ALTAR_LAST = new java.util.LinkedHashMap<>(64, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(java.util.Map.Entry<java.util.UUID, Long> eldest) {
			return size() > 512;
		}
	};

	private AnomalyNodes() {
	}

	/** Счётчик тиков: узлы работают раз в две секунды. */
	private static int nodeTicker;

	public static void register() {
		// Алтарь: правый клик по якорю-алтарю — обмен. Ваниль этот блок так не использует
		// (заряженный якорь взрывается), поэтому отменять ничего не ломаем.
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
			if (!AnomalyMod.config.enabled || !AnomalyMod.config.nodes_enabled) {
				return InteractionResult.PASS;
			}
			if (!(player instanceof ServerPlayer serverPlayer) || hand != net.minecraft.world.InteractionHand.MAIN_HAND) {
				return InteractionResult.PASS;
			}
			if (!(level instanceof ServerLevel serverLevel)
					|| !serverLevel.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)
					|| !AnomalyRules.activePlayer(serverPlayer)) {
				return InteractionResult.PASS;
			}
			BlockPos pos = hit.getBlockPos();
			if (AnomalyRules.inSafeZone(pos.getX(), pos.getZ())) {
				return InteractionResult.PASS;
			}
			if (!level.getBlockState(pos).is(Blocks.LODESTONE)) {
				return InteractionResult.PASS;
			}
			Anomaly anomaly = altarAt(serverLevel, pos);
			if (anomaly == null) {
				return InteractionResult.PASS;
			}
			useAltar(serverLevel, serverPlayer, anomaly);
			return InteractionResult.SUCCESS;
		});

		// Якоря: ломать можно только изнутри зоны. Иначе якоря, оставшиеся в чистом поле
		// после дрейфа, снимались бы без входа в аномалию — а это награда без риска.
		PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, blockEntity) -> {
			if (!AnomalyMod.config.enabled || !AnomalyMod.config.nodes_enabled) {
				return true;
			}
			if (!(level instanceof ServerLevel serverLevel)
					|| !serverLevel.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)
					|| !(player instanceof ServerPlayer breakingPlayer)
					|| !AnomalyRules.activePlayer(breakingPlayer)) {
				return true;
			}
			if (!state.is(Blocks.CRYING_OBSIDIAN) || AnomalyRules.inSafeZone(pos.getX(), pos.getZ())) {
				return true;
			}
			Anomaly anomaly = anchorAt(serverLevel, pos);
			if (anomaly == null || !(player instanceof ServerPlayer serverPlayer)) {
				return true;
			}
			Zone zone = anomaly.zone(AnomalyClock.now());
			if (zone.contains(serverPlayer.getX(), serverPlayer.getZ())) {
				return true;
			}
			// у мелкой зоны якорь может торчать за край: 62 % от 160 блоков — это 100 блоков
			// от ядра, а зона может быть меньше. Такой зоне разрешаем, но у большой — только
			// изнутри: иначе дрейф выносит якоря в чистое поле и рейд становится бесплатным
			if (zone.radius() < 180.0) {
				return true;
			}
			serverLevel.playSound(null, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
					SoundEvents.VILLAGER_NO, SoundSource.BLOCKS, 0.7f, 0.6f);
			return false;
		});

		// Якоря: сломал третий — зона схлопывается.
		PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, blockEntity) -> {
			if (!AnomalyMod.config.enabled || !AnomalyMod.config.nodes_enabled) {
				return;
			}
			if (!(level instanceof ServerLevel serverLevel)
					|| !serverLevel.dimension().equals(net.minecraft.world.level.Level.OVERWORLD)
					|| !(player instanceof ServerPlayer breakingPlayer)
					|| !AnomalyRules.activePlayer(breakingPlayer)) {
				return;
			}
			if (!state.is(Blocks.CRYING_OBSIDIAN) || AnomalyRules.inSafeZone(pos.getX(), pos.getZ())) {
				return;
			}
			Anomaly anomaly = anchorAt(serverLevel, pos);
			if (anomaly == null) {
				return;
			}
			int bit = anchorIndex(anomaly, pos);
			if (bit < 0) {
				return;
			}
			anomaly.anchors_broken |= 1 << bit;
			serverLevel.playSound(null, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
					SoundEvents.RESPAWN_ANCHOR_DEPLETE.value(), SoundSource.BLOCKS, 1.0f, 0.6f);
			if (Integer.bitCount(anomaly.anchors_broken) >= 3) {
				// третий якорь обрушивает зону безусловно: сломанные якоря не возвращаются,
				// и проверка «игрок внутри» оставляла зону несхлопываемой навсегда, если
				// третий удар пришёлся снаружи (якоря стоят на 62 % радиуса рейда)
				ServerPlayer actor = player instanceof ServerPlayer sp ? sp : null;
				collapse(serverLevel, anomaly, actor);
			}
		});
	}

	/**
	 * Раз в секунду: доставить узлы зоне рядом с игроком и восстановить кладовую.
	 * <p>
	 * Узлы ставятся по одному, каждый — когда загружен его чанк: у зоны радиусом 3к алтарь и якоря
	 * далеко от ядра, и ждать, пока игрок дойдёт до ядра, значило бы оставить рейд без якорей.
	 */
	public static void tick(MinecraftServer server, ServerLevel level, AnomalyConfig config) {
		if (!AnomalyRules.isOverworld(level)) {
			return;
		}
		if (!config.nodes_enabled) {
			return;
		}
		// раз в две секунды: узлы — не эффект, им хватает; полная прокрутка поля на каждого
		// игрока каждую секунду — это третья лишняя копия работы tickPlayer
		if ((++nodeTicker & 1) != 0) {
			return;
		}
		// одна попытка постановки на проход, а не залп по всем зонам рядом: у каждой попытки
		// до двух синхронных getChunk, и десяток зон в одном тике — это фриз
		int nodeBudget = 1;
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.level() != level || !AnomalyRules.activePlayer(player)) {
				continue;
			}
			if (nodeBudget <= 0) {
				break;
			}
			for (Zone zone : AnomalyField.near(level, player.getX(), player.getZ(), REACH + NODE_SPREAD)) {
				if (nodeBudget <= 0) {
					break;
				}
				if (AnomalyRules.inSafeZone(zone.x(), zone.z())) {
					continue;
				}
				if (zone.remnant() || zone.precursor()) {
					continue;
				}
				Anomaly anomaly = zone.anomaly();
				if (anomaly == null) {
					continue;
				}
				// пропускаем только полностью укомплектованную зону: nodes_placed ставится уже
				// при первом узле, и «кладовая легла, якорь в лаве» иначе застывало навсегда
				if (anomaly.node_cache_ok && anomaly.node_altar_ok && anomaly.anchors_placed == 7) {
					continue;
				}
				long nowMs = System.currentTimeMillis();
				if (zone.signedDistance(player.getX(), player.getZ()) <= 0.0) {
					// игрок вошёл в зону — это новый визит: лимит попыток сбрасывается, иначе
					// зона с водой/лавой на месте кладовой оставалась без неё навсегда
					anomaly.node_tries = 0;
					anomaly.node_load_waits = 0;
				}
				if (anomaly.node_tries >= 6 || nowMs - anomaly.node_try_ms < 120_000L) {
					// не встаёт (океан, лава, чужой блок): не долбим чанки каждые две секунды
					continue;
				}
				// у зоны побольше узлы стоят не в ядре, а на 30 % радиуса рейда (до 360 блоков):
				// мерить до ядра значило бы, что алтарь и внешний якорь такой зоны не встанут никогда.
				// Геометрия — ровно та же, что в placeNodes
				double r = Double.isFinite(anomaly.node_r) && anomaly.node_r > 0.0
						? anomaly.node_r : nodeRadius(zone.radius());
				double cx = Double.isFinite(anomaly.node_cx) && anomaly.node_r > 0.0
						? anomaly.node_cx : zone.coreX() + Math.cos(baseAngle(anomaly)) * r;
				double cz = Double.isFinite(anomaly.node_cz) && anomaly.node_r > 0.0
						? anomaly.node_cz : zone.coreZ() + Math.sin(baseAngle(anomaly)) * r;
				double reach = REACH + NODE_SPREAD + r;
				if (Math.hypot(cx - player.getX(), cz - player.getZ()) > reach) {
					continue;
				}
				// чанки узлов грузим сами: surface() на незагруженном чанке возвращает null,
				// и узел молча не появляется (это и резало алтарь и якоря у крупных зон).
				// За проход запрашивается не больше одного чанка: пять тикетов в одном тике —
				// это пять генераций мира, а вернуться можно через следующий проход
				boolean deferred = false;
				boolean budgetOut = false;
				int spot = -1;
				for (double[] at : nodeSpots(anomaly, cx, cz, r)) {
					spot++;
					// уже стоящий узел не требует загрузки: иначе два запроса всегда уходят на
					// сундук и алтарь, а до якорей дело не доходит
					boolean done = switch (spot) {
						case 0 -> anomaly.node_cache_ok;
						case 1 -> anomaly.node_altar_ok;
						default -> (anomaly.anchors_placed & (1 << (spot - 2))) != 0;
					};
					if (done) {
						continue;
					}
					int cx2 = (int) Math.floor(at[0]) >> 4;
					int cz2 = (int) Math.floor(at[1]) >> 4;
					if (AnomalyChunks.loaded(level, cx2, cz2)) {
						continue;
					}
					if (!AnomalyScars.chunkBudgetAllows(AnomalyField.data(), AnomalyMod.config, nowMs)) {
						// суточный лимит генерации кончился: это не попытка и не ожидание чанка,
						// место ждёт следующих суток. Списывать за это попытку нельзя — шесть
						// таких отказов навсегда глушили зону
						budgetOut = true;
						break;
					}
					// с c2me 26.3 синхронная генерация в тик-потоке вешает сервер:
					// просим чанк тикетом и вернёмся к узлам в следующем проходе
					AnomalyScars.requestChunkBudgeted(level, cx2, cz2);
					deferred = true;
					break;
				}
				if (!budgetOut) {
					nodeBudget--;
				}
				if (!deferred) {
					// попытка засчитывается только когда место реально пробовали поставить.
					// Запрос тикета и «бюджет генерации кончился» — не попытка: иначе шесть
					// таких проходов съедали node_tries, и зона навсегда оставалась без узлов
					anomaly.node_tries++;
					anomaly.node_load_waits = 0;
					anomaly.node_try_ms = nowMs;
				} else if (!budgetOut && ++anomaly.node_load_waits >= 30) {
					// тридцать проходов (около минуты) ждали чанк и не дождались: тикет живёт
					// 60 с, значит чанк не сгенерировать. Считаем это неудачной попыткой, иначе
					// такая зона держала бы бюджет узлов и другим узлам не доставалось бы прохода
					anomaly.node_load_waits = 0;
					anomaly.node_tries++;
					anomaly.node_try_ms = nowMs;
				}
				placeNodes(level, anomaly, zone);
			}
		}
		// восстановление кладовой — для всех зон с узлами, а не только для тех, что рядом с игроком:
		// у недрейфовавшей зоны кладовая в 0–160 блоках от ядра, то есть всегда «рядом», и проверка
		// занятости по 512 блокам отменяла бы восстановление навсегда. Один лоад чанка на тик:
		// после простоя сотни зон могут быть «готовы», и все лоады в одном тике — это фриз
		int budget = 1;
		for (Anomaly anomaly : AnomalyField.raw()) {
			if (budget <= 0) {
				break;
			}
			if (!anomaly.nodes_placed || anomaly.remnant || !anomaly.node_cache_ok) {
				continue;
			}
			if (restoreCache(level, anomaly, occupied(server, level, anomaly))) {
				budget--;
			}
		}
	}

	// --- постановка узлов ---

	/**
	 * Доставить недостающие узлы. Возвращает true, если что-то появилось.
	 * Координаты узлов фиксируются при первой попытке и потом не меняются: зона дрейфует,
	 * а узлы остаются там, где игрок их нашёл.
	 */
	private static boolean placeNodes(ServerLevel level, Anomaly anomaly, Zone zone) {
		if (!AnomalyRules.activePoint(level, zone.x(), zone.z())) {
			return false;
		}
		if (!Double.isFinite(anomaly.node_r) || anomaly.node_r <= 0.0) {
			// кладовую ставим НЕ в ядре: в ядре 34 HP/мин, и «приз» за рейд обходился дороже
			// дропа. Точка узлов на 30 % радиуса зоны — это уже риск, но ещё достижимо
			anomaly.node_r = nodeRadius(zone.radius());
			double angle = baseAngle(anomaly);
			anomaly.node_cx = zone.coreX() + Math.cos(angle) * anomaly.node_r;
			anomaly.node_cz = zone.coreZ() + Math.sin(angle) * anomaly.node_r;
			anomaly.anchors_broken = 0;
			anomaly.anchors_placed = 0;
			anomaly.node_cache_ok = false;
			anomaly.node_altar_ok = false;
			anomaly.node_cache_ms = 0L;
			// точка привязки узлов должна пережить рестарт, даже если ни один узел не встал
			// (океан, лёд, лава): иначе после рестарта она пересчитается от сдвинувшегося ядра
			AnomalyField.markDirty();
		}
		if (!AnomalyRules.activePoint(level, anomaly.node_cx, anomaly.node_cz)) {
			return false;
		}
		boolean changed = false;
		if (!anomaly.node_cache_ok) {
			BlockPos cache = surface(level, anomaly.node_cx, anomaly.node_cz);
			if (cache != null) {
				placeChest(level, anomaly, cache);
				anomaly.node_cy = cache.getY();
				anomaly.node_cache_ms = System.currentTimeMillis();
				anomaly.node_cache_ok = true;
				changed = true;
			}
		}
		if (!anomaly.node_altar_ok) {
			double[] altar = nodeSpots(anomaly, anomaly.node_cx, anomaly.node_cz, anomaly.node_r).get(1);
			BlockPos altarPos = AnomalyRules.activePoint(level, altar[0], altar[1])
					? adoptOrSpot(level, altar[0], altar[1], Blocks.LODESTONE) : null;
			if (altarPos != null) {
				if (!level.getBlockState(altarPos).is(Blocks.LODESTONE)) {
					level.setBlock(altarPos, Blocks.LODESTONE.defaultBlockState(), Block.UPDATE_ALL);
				}
				anomaly.node_altar_ok = true;
				anomaly.node_altar_cy = altarPos.getY();
				changed = true;
			}
		}
		for (int i = 0; i < 3; i++) {
			int bit = 1 << i;
			if ((anomaly.anchors_placed & bit) != 0) {
				continue;
			}
			double[] anchor = anchorSpot(anomaly, i);
			if (!AnomalyRules.activePoint(level, anchor[0], anchor[1])) {
				continue;
			}
			BlockPos anchorPos = adoptOrSpot(level, anchor[0], anchor[1], Blocks.CRYING_OBSIDIAN);
			if (anchorPos != null) {
				if (!level.getBlockState(anchorPos).is(Blocks.CRYING_OBSIDIAN)) {
					level.setBlock(anchorPos, Blocks.CRYING_OBSIDIAN.defaultBlockState(), Block.UPDATE_ALL);
				}
				anomaly.anchors_placed |= bit;
				if (anomaly.anchor_ys == null || anomaly.anchor_ys.length != 3) {
					anomaly.anchor_ys = new int[3];
				}
				anomaly.anchor_ys[i] = anchorPos.getY();
				changed = true;
			}
		}
		if (!changed) {
			return false;
		}
		// узел есть, даже если кладовая не встала (лёд, лава, чужая постройка):
		// алтарь и якоря обязаны работать сами по себе
		anomaly.nodes_placed = true;
		// звук у ядра — только если ядро в загруженном чанке: getHeight на незагруженном
		// тянет генерацию в тик-потоке (с c2me 26.3 это дедлок). Иначе вешаем звук на кладовую
		int coreX = (int) Math.floor(zone.coreX());
		int coreZ = (int) Math.floor(zone.coreZ());
		boolean coreLoaded = AnomalyChunks.loaded(level, coreX >> 4, coreZ >> 4);
		int coreY = coreLoaded
				? level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, coreX, coreZ)
				: (int) anomaly.node_cy;
		// y = 0 значит «кладовая так и не встала»: звук с нулевой высоты не слышно и он врёт
		if ((coreLoaded || anomaly.node_cy > 0.0) && AnomalyRules.activePoint(level, zone.coreX(), zone.coreZ())) {
			level.playSound(null, zone.coreX(), coreY, zone.coreZ(),
					SoundEvents.BEACON_ACTIVATE, SoundSource.AMBIENT, 0.8f, 0.7f);
		}
		// только пометка: снимок поля на 1.3 МБ не должен попадать в тик игрока. Периодика
		// (30 с) и остановка сервера и так его запишут
		AnomalyField.markDirty();
		return true;
	}

	/**
	 * Кладовая: если её разобрали, а зона жива, раз в 25 минут сундук появляется снова.
	 * Пока в зоне стоит игрок, кладовая не восстанавливается: иначе кемпинг у сундука —
	 * бесконечный лут, а «кемпинг невыгоден» — правило мода, а не пожелание.
	 * <p>
	 * Чанк грузим только когда восстанавливать реально есть что: пока сундук на месте,
	 * лоад каждые 25 минут на каждую зону поля — это сотни блокирующих чтений с диска впустую.
	 */
	private static boolean restoreCache(ServerLevel level, Anomaly anomaly, boolean occupied) {
		if (!AnomalyRules.activePoint(level, anomaly.node_cx, anomaly.node_cz)) {
			return false;
		}
		if (!anomaly.node_cache_ok || anomaly.remnant || anomaly.cache_restores >= CACHE_MAX_RESTORES) {
			return false;
		}
		long now = System.currentTimeMillis();
		BlockPos pos = blockPos(anomaly.node_cx, anomaly.node_cy, anomaly.node_cz);
		if (occupied) {
			// отсчёт начинается с момента, когда рядом никого не осталось, а не с прошлой выдачи.
			// Игрок рядом — чанк загружен, значит бесплатно видно, забрали ли сундук: без этого
			// рефилл узнавал бы о пропаже лишь при следующей загрузке чанка
			anomaly.node_cache_ms = now;
			if (!anomaly.cache_looted && AnomalyChunks.loaded(level, pos.getX() >> 4, pos.getZ() >> 4)
					&& !level.getBlockState(pos).is(Blocks.CHEST)) {
				anomaly.cache_looted = true;
				AnomalyField.markDirty();
			}
			return false;
		}
		if (!anomaly.cache_looted) {
			// восстанавливать нечего: сундук на месте (или его никто не трогал)
			return false;
		}
		if (!cacheDue(anomaly.node_cache_ms, now, false)) {
			return false;
		}
		if (!AnomalyChunks.loaded(level, pos.getX() >> 4, pos.getZ() >> 4)) {
			// чанк выгружен: рефилл произойдёт, когда игрок подойдёт ближе 64 блоков и чанк
			// загрузится сам. Синхронной генерации здесь нет — она стоила 10–50 мс в тике
			return false;
		}
		if (level.getBlockState(pos).is(Blocks.CHEST)) {
			// сундук уже вернули (или его не ломали): флаг снимаем, ждём следующего раза
			anomaly.cache_looted = false;
			anomaly.node_cache_ms = now;
			return true;
		}
		if (!level.getBlockState(pos).canBeReplaced()) {
			// место заняли (постройка, обвал): ждём следующего окна, а не проверяем каждый тик.
			// true: чанк уже загружен выше, и бюджет «один лоад за проход» должен его учесть
			anomaly.node_cache_ms = now;
			return true;
		}
		placeChest(level, anomaly, pos);
		anomaly.node_cache_ms = now;
		anomaly.cache_restores++;
		anomaly.cache_looted = false;
		AnomalyField.markDirty();
		return true;
	}

	/** Пора ли восстанавливать кладовую: чистая функция, по ней же гоняется самопроверка. */
	static boolean cacheDue(long lastMs, long now, boolean occupied) {
		if (occupied) {
			return false;
		}
		return lastMs <= 0L || now - lastMs >= CACHE_RESTORE_MS;
	}

	/** Стоит ли кто-то в зоне или у кладовой: пока стоит, зона «кормится», а кладовая молчит. */
	private static boolean occupied(MinecraftServer server, ServerLevel level, Anomaly anomaly) {
		double cx = anomaly.node_cx;
		double cz = anomaly.node_cz;
		for (ServerPlayer other : server.getPlayerList().getPlayers()) {
			if (other.level() != level) {
				continue;
			}
			// 64 блока, а не 512: чанк на 512 уже выгружен, и «занято» не снималось бы никогда —
			// рефилл кладовой был мёртв на живом сервере
			if (Math.hypot(other.getX() - cx, other.getZ() - cz) < CACHE_CLEAR) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Поверхность для узла. В океане `MOTION_BLOCKING` даёт воду, поэтому там спускаемся
	 * по `OCEAN_FLOOR` до дна: кладовая на дне — лучше, чем зона вообще без рейда.
	 */
	private static BlockPos surface(ServerLevel level, double x, double z) {
		int bx = (int) Math.floor(x);
		int bz = (int) Math.floor(z);
		if (!AnomalyChunks.loaded(level, bx >> 4, bz >> 4)) {
			return null;
		}
		int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz);
		BlockState ground = level.getBlockState(new BlockPos(bx, Math.max(level.getMinY(), y - 1), bz));
		if (!ground.getFluidState().isEmpty() || fragile(ground)) {
			y = level.getHeight(Heightmap.Types.OCEAN_FLOOR, bx, bz);
			ground = level.getBlockState(new BlockPos(bx, Math.max(level.getMinY(), y - 1), bz));
		}
		if (y <= level.getMinY() + 2 || y >= level.getMaxY() - 2 || fragile(ground)) {
			return null;
		}
		BlockPos pos = new BlockPos(bx, y, bz);
		BlockState above = level.getBlockState(pos);
		// под лавой узлы не ставим: сундук, который нельзя открыть, — не награда;
		// вода — можно: в океане узлы стоят на дне, и это лучше, чем зона без рейда
		boolean water = above.is(Blocks.WATER);
		if (above.getFluidState().is(net.minecraft.tags.FluidTags.LAVA)
				|| !(above.canBeReplaced() || water)) {
			return null;
		}
		return pos;
	}

	/**
	 * Место для узла: если блок этого типа уже стоит в колонке (±2 по высоте), усыновляем его —
	 * так узлы, поставленные до появления записи высот, не задваиваются. Иначе берём поверхность.
	 */
	private static BlockPos adoptOrSpot(ServerLevel level, double x, double z, Block block) {
		if (!AnomalyRules.activePoint(level, x, z)) {
			return null;
		}
		BlockPos pos = surface(level, x, z);
		if (pos == null) {
			return null;
		}
		for (int dy = -2; dy <= 2; dy++) {
			BlockPos near = pos.offset(0, dy, 0);
			if (level.getBlockState(near).is(block)) {
				return near;
			}
		}
		return pos;
	}

	/** Свободное место в кольце 3..6 блоков от ядра: там, где кладовая уже стоит, награду не поставить. */
	private static BlockPos ringSpot(ServerLevel level, double cx, double cz) {
		for (double radius = 3.0; radius <= 6.0; radius += 1.5) {
			for (int i = 0; i < 8; i++) {
				double angle = i * Math.PI / 4.0;
				BlockPos pos = surface(level, cx + Math.cos(angle) * radius, cz + Math.sin(angle) * radius);
				if (pos != null) {
					return pos;
				}
			}
		}
		return null;
	}

	private static boolean fragile(BlockState state) {
		return state.is(Blocks.ICE) || state.is(Blocks.PACKED_ICE) || state.is(Blocks.BLUE_ICE)
				|| state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.POWDER_SNOW);
	}

	// --- лут ---

	static void placeChest(ServerLevel level, Anomaly anomaly, BlockPos pos) {
		level.setBlock(pos, Blocks.CHEST.defaultBlockState()
				.setValue(ChestBlock.FACING, Direction.SOUTH), Block.UPDATE_ALL);
		fillChest(level, anomaly, pos, 1.0);
	}

	private static void fillChest(ServerLevel level, Anomaly anomaly, BlockPos pos, double multiplier) {
		if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
			return;
		}
		chest.clearContent();
		Random rnd = new Random(anomaly.id * 0x2545F4914F6CDD1DL ^ (long) (multiplier * 1000));
		int slot = 0;
		for (ItemStack stack : lootFor(AnomalyClass.byId(anomaly.cls), rnd)) {
			if (slot >= chest.getContainerSize()) {
				break;
			}
			int count = Math.max(1, (int) Math.round(stack.getCount() * multiplier));
			// copyWithCount, а не new ItemStack(item, count): иначе теряются компоненты
			// (зачарования, зелья, имя) и «награда» приходит пустышкой
			chest.setItem(slot++, stack.copyWithCount(count));
		}
	}

	/** Лут по классу: безопасная кормит, смертельная даёт то, за чем идут. Детерминирован по сиду. */
	static List<ItemStack> lootFor(AnomalyClass cls, Random rnd) {
		List<ItemStack> loot = new ArrayList<>();
		switch (cls) {
			case SAFE -> {
				// Зелёное кольцо — не склад на дороге: там нет классового урона, значит платить
				// должна редкость. Только предметы без компонентов: пустая «зачарованная книга»
				// приходила бы без чар (чары в 26.2 живут в stored_enchantments)
				loot.add(new ItemStack(Items.EXPERIENCE_BOTTLE, 3 + rnd.nextInt(5)));
				loot.add(new ItemStack(Items.AMETHYST_SHARD, 4 + rnd.nextInt(6)));
				loot.add(new ItemStack(Items.BREAD, 2 + rnd.nextInt(3)));
				if (rnd.nextBoolean()) {
					loot.add(new ItemStack(Items.LAPIS_LAZULI, 8 + rnd.nextInt(16)));
				}
				if (rnd.nextInt(3) == 0) {
					loot.add(new ItemStack(Items.IRON_INGOT, 2 + rnd.nextInt(3)));
				}
			}
			case DANGER -> {
				loot.add(new ItemStack(Items.DIAMOND, 1 + rnd.nextInt(2)));
				loot.add(new ItemStack(Items.EMERALD, 1 + rnd.nextInt(3)));
				loot.add(new ItemStack(Items.IRON_BLOCK, 1));
				loot.add(new ItemStack(Items.EXPERIENCE_BOTTLE, 1 + rnd.nextInt(3)));
				if (rnd.nextBoolean()) {
					loot.add(new ItemStack(Items.GOLDEN_APPLE));
				}
			}
			case DEADLY -> {
				loot.add(new ItemStack(Items.DIAMOND, 2 + rnd.nextInt(3)));
				loot.add(new ItemStack(Items.EXPERIENCE_BOTTLE, 2 + rnd.nextInt(4)));
				// «за чем идут» — но не гарантия: незерит в 30 %, тотем в 25 %.
				// Иначе кладовая превращается в станок, и в даль не идут за риском, а ходят за лутом
				if (rnd.nextInt(10) < 3) {
					loot.add(new ItemStack(Items.NETHERITE_INGOT));
				}
				if (rnd.nextInt(4) == 0) {
					loot.add(new ItemStack(Items.TOTEM_OF_UNDYING));
				}
				if (rnd.nextBoolean()) {
					loot.add(new ItemStack(Items.GOLD_BLOCK));
				}
			}
		}
		return loot;
	}

	// --- алтарь ---

	private static void useAltar(ServerLevel level, ServerPlayer player, Anomaly anomaly) {
		long now = System.currentTimeMillis();
		Long last = ALTAR_LAST.get(player.getUUID());
		if (last != null && now - last < ALTAR_COOLDOWN_MS) {
			return;
		}
		// обмен по клику: узел может уехать из зоны вместе с дрейфом, и требование «внутри»
		// делало алтарь мёртвым. Цена — урон от самой зоны, а не формальная проверка.
		// Лимит обменов лежит в файле поля: в памяти он сбрасывался перезаходом на сервер
		if (anomaly.altar_trades >= ALTAR_MAX_TRADES) {
			level.playSound(null, player.getX(), player.getY(), player.getZ(),
					SoundEvents.VILLAGER_NO, SoundSource.BLOCKS, 0.8f, 0.5f);
			return;
		}
		if (player.experienceLevel < ALTAR_LEVELS) {
			level.playSound(null, player.getX(), player.getY(), player.getZ(),
					SoundEvents.VILLAGER_NO, SoundSource.BLOCKS, 0.8f, 0.7f);
			return;
		}
		// плата — остаток; на потолке она нулевая, и алтарь закрывается,
		// иначе тотемы льются за опыт без предела
		boolean residue = AnomalyMod.config.residue_enabled;
		if (residue && !canTrade(AnomalyResidue.hours(player.getUUID()), AnomalyMod.config.residue_cap_hours)) {
			level.playSound(null, player.getX(), player.getY(), player.getZ(),
					SoundEvents.VILLAGER_NO, SoundSource.BLOCKS, 0.8f, 0.5f);
			return;
		}
		ALTAR_LAST.put(player.getUUID(), now);
		anomaly.altar_trades++;
		AnomalyField.markDirty();
		player.giveExperienceLevels(-ALTAR_LEVELS);
		AnomalyClass cls = AnomalyClass.byId(anomaly.cls);
		Random rnd = new Random(player.getUUID().getLeastSignificantBits() ^ System.nanoTime());
		ItemStack prize;
		if (cls == AnomalyClass.DEADLY) {
			// тотема здесь нет: он остался редкой находкой в кладовой, а не товаром
			prize = rnd.nextBoolean() ? new ItemStack(Items.NETHERITE_INGOT, 1 + rnd.nextInt(2))
					: new ItemStack(Items.ENCHANTED_GOLDEN_APPLE);
		} else if (cls == AnomalyClass.DANGER) {
			prize = rnd.nextBoolean() ? new ItemStack(Items.DIAMOND, 4 + rnd.nextInt(4))
					: new ItemStack(Items.ENCHANTED_GOLDEN_APPLE);
		} else {
			prize = new ItemStack(Items.IRON_BLOCK, 2 + rnd.nextInt(3));
		}
		// 26.3: у выдачи в инвентарь появился Prediction — серверу нужен SERVER_ONLY,
		// иначе дроп уходит в клиентское предсказание
		player.getInventory().placeItemBackInInventory(prize, Prediction.SERVER_ONLY);
		// алтарь берёт своё, но не часами: 1.5–3 ч за обмен означали, что три обмена
		// включают «печать ада» на 8 ч и лучшая награда мода закрывает Нижний
		if (residue) {
			AnomalyResidue.add(player.getUUID(), 0.35 + rnd.nextDouble() * 0.4);
		}
		level.playSound(null, player.getX(), player.getY(), player.getZ(),
				SoundEvents.BEACON_ACTIVATE, SoundSource.BLOCKS, 0.9f, 0.6f);
		level.sendParticles(player, ParticleTypes.ENCHANT, true, true,
				player.getX(), player.getY() + 1.0, player.getZ(), 24, 0.8, 1.2, 0.8, 0.4);
	}

	// --- якоря и коллапс ---

	private static BlockPos collapse(ServerLevel level, Anomaly anomaly, ServerPlayer actor) {
		if (!AnomalyRules.activePoint(level, anomaly.node_cx, anomaly.node_cz)) {
			return null;
		}
		Zone zone = anomaly.zone(AnomalyClock.now());
		// чанки вокруг узла грузим ДО поиска места: ringSpot на незагруженном чанке возвращает
		// null, и награда падала бы в колонку кладовой (а fillChest её чистит)
		int nodeChunkX = (int) Math.floor(anomaly.node_cx) >> 4;
		int nodeChunkZ = (int) Math.floor(anomaly.node_cz) >> 4;
		// синхронную догрузку убрали: с c2me 26.3 она вешает сервер. ringSpot на
		// незагруженном чанке вернёт null, и награда уйдёт в колонку кладовой.
		// Девять тикетов разом — это девять генераций мира, поэтому они идут через
		// суточный лимит, как у следов и узлов: коллапс не должен его обходить
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				AnomalyScars.requestChunkBudgeted(level, nodeChunkX + dx, nodeChunkZ + dz);
			}
		}
		// награда там же, где кладовая: узлы прибиты к точке постановки, а зона с тех пор
		// уехала на километры — волна и лут не должны ждать игрока в чистом поле
		BlockPos reward = ringSpot(level, anomaly.node_cx, anomaly.node_cz);
		if (reward == null) {
			reward = surface(level, zone.coreX(), zone.coreZ());
		}
		// на колонку кладовой не встаём никогда: там могут лежать вещи игрока
		if (reward != null && (reward.equals(blockPos(anomaly.node_cx, anomaly.node_cy, anomaly.node_cz))
				|| AnomalyRules.inSafeZone(reward.getX(), reward.getZ()))) {
			reward = null;
		}
		double cx = reward != null ? reward.getX() + 0.5 : anomaly.node_cx;
		double cz = reward != null ? reward.getZ() + 0.5 : anomaly.node_cz;
		Random rnd = new Random(anomaly.id * 0x9E3779B97F4A7C15L);
		AnomalyClass cls = AnomalyClass.byId(anomaly.cls);
		int mobs = cls == AnomalyClass.DEADLY ? 5 : cls == AnomalyClass.DANGER ? 3 : 2;
		// без найденного места мобов не спавним: node_cy равен 0, если кладовая не вставала,
		// и прежний y = node_cy отправлял их в бедрок. Волна и звук при этом остаются
		if (reward != null) {
			for (int i = 0; i < mobs; i++) {
				double angle = rnd.nextDouble() * Math.PI * 2.0;
				double distance = 3.0 + rnd.nextDouble() * 6.0;
				double x = cx + Math.cos(angle) * distance;
				double z = cz + Math.sin(angle) * distance;
				int bx = (int) Math.floor(x);
				int bz = (int) Math.floor(z);
				if (AnomalyRules.inSafeZone(bx, bz)) {
					continue;
				}
				// высота по точке, но только в загруженном чанке (иначе getHeight тянет
				// генерацию в тик-потоке); край на склоне — там рельеф может быть выше награды
				int y = AnomalyChunks.loaded(level, bx >> 4, bz >> 4)
						? level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz)
						: reward.getY();
				Mob mob = rnd.nextBoolean()
						? EntityTypes.ZOMBIE.create(level, EntitySpawnReason.EVENT)
						: EntityTypes.SKELETON.create(level, EntitySpawnReason.EVENT);
				if (mob == null) {
					continue;
				}
				mob.snapTo(x + 0.5, y + 0.1, z + 0.5, rnd.nextFloat() * 360f, 0f);
				level.addFreshEntity(mob);
				if (actor != null) {
					mob.setTarget(actor);
				}
			}
		}
		// награда за рейд: отдельный сундук рядом с кладовой. В саму кладовую не лезем —
		// там может лежать то, что игрок оставил, и стирать чужие вещи мод не имеет права
		if (reward != null) {
			level.setBlock(reward, Blocks.CHEST.defaultBlockState()
					.setValue(ChestBlock.FACING, Direction.SOUTH), Block.UPDATE_ALL);
			fillChest(level, anomaly, reward, 1.6);
		}
		int coreY = reward != null ? reward.getY() : (int) anomaly.node_cy;
		// y = 0 — кладовая не вставала: звук и пыль с нулевой высоты не видны и не слышны
		if (reward != null || anomaly.node_cy > 0.0) {
			level.playSound(null, cx, coreY, cz, SoundEvents.END_PORTAL_SPAWN, SoundSource.AMBIENT, 1.0f, 0.7f);
			level.sendParticles(ParticleTypes.EXPLOSION, cx, coreY + 1.0, cz, 8, 3.0, 1.5, 3.0, 0.0);
		}
		AnomalyField.remove(anomaly.id);
		return reward;
	}

	// --- поиск узлов по позиции ---

	private static Anomaly altarAt(ServerLevel level, BlockPos pos) {
		for (Anomaly anomaly : AnomalyField.all()) {
			if (!anomaly.node_altar_ok || anomaly.remnant) {
				continue;
			}
			double[] altar = nodeSpots(anomaly, anomaly.node_cx, anomaly.node_cz, anomaly.node_r).get(1);
			if ((int) Math.floor(altar[0]) == pos.getX() && (int) Math.floor(altar[1]) == pos.getZ()
					&& (int) Math.round(anomaly.node_altar_cy) == pos.getY()) {
				return anomaly;
			}
		}
		return null;
	}

	private static Anomaly anchorAt(ServerLevel level, BlockPos pos) {
		for (Anomaly anomaly : AnomalyField.all()) {
			if (!anomaly.nodes_placed || anomaly.remnant) {
				continue;
			}
			if (anchorIndex(anomaly, pos) >= 0) {
				return anomaly;
			}
		}
		return null;
	}

	private static int anchorIndex(Anomaly anomaly, BlockPos pos) {
		if (anomaly.anchor_ys == null || anomaly.anchor_ys.length != 3) {
			return -1;
		}
		for (int i = 0; i < 3; i++) {
			if (anomaly.anchor_ys[i] != pos.getY()) {
				continue;
			}
			double[] anchor = anchorSpot(anomaly, i);
			if ((int) Math.floor(anchor[0]) == pos.getX() && (int) Math.floor(anchor[1]) == pos.getZ()) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * Одна точка узла относительно кладовой: смещение меньше самого узла (см. nodeSpots).
	 * Прежний вариант умножал расстояние до ядра (до 360) на 0.32/0.62 и выносил якоря
	 * за границу зоны.
	 */
	/** Точка i-го якоря: ровно та же, что в nodeSpots и в тесте, иначе «сломан» не тот блок. */
	static double[] anchorSpot(Anomaly anomaly, int index) {
		return nodeSpots(anomaly, anomaly.node_cx, anomaly.node_cz, anomaly.node_r).get(index + 2);
	}

	static double[] nodePos(Anomaly anomaly, double angle, double rings) {
		double radius = Math.max(10.0, Math.min(28.0, anomaly.node_r * 0.02)) * rings;
		return new double[]{
				anomaly.node_cx + Math.cos(angle) * radius,
				anomaly.node_cz + Math.sin(angle) * radius
		};
	}

	static double baseAngle(Anomaly anomaly) {
		return (anomaly.id * 2.399963229728653) % (Math.PI * 2.0);
	}

	/** Поставить узлы немедленно: отладочная команда, не ждёт подхода игрока. */
	public static boolean placeNow(ServerLevel level, Anomaly anomaly) {
		if (anomaly.remnant) {
			return false;
		}
		Zone zone = anomaly.zone(AnomalyClock.now());
		if (!Double.isFinite(anomaly.node_r) || anomaly.node_r <= 0.0) {
			// ту же привязку, что делает placeNodes: узлы на 30 % радиуса зоны от ядра
			anomaly.node_r = nodeRadius(zone.radius());
			double angle = baseAngle(anomaly);
			anomaly.node_cx = zone.coreX() + Math.cos(angle) * anomaly.node_r;
			anomaly.node_cz = zone.coreZ() + Math.sin(angle) * anomaly.node_r;
		}
		// команда — отладка: чанки узлов грузим сами, иначе ставить некуда
		if (!AnomalyRules.activePoint(level, anomaly.node_cx, anomaly.node_cz)) {
			return false;
		}
		for (double[] at : nodeSpots(anomaly, anomaly.node_cx, anomaly.node_cz, anomaly.node_r)) {
			if (AnomalyRules.activePoint(level, at[0], at[1])) {
				level.getChunk((int) Math.floor(at[0]) >> 4, (int) Math.floor(at[1]) >> 4);
			}
		}
		return placeNodes(level, anomaly, zone);
	}

	/**
	 * Радиус рейда — заход от края, а не дорога к ядру: узлы стоят в 120–360 блоках внутрь
	 * от границы. На R=3000 узлы в 360 от центра означали 2.6 км по полю с уроном, и платить
	 * за приз приходилось дороже самого приза.
	 */
	static double nodeRadius(double zoneRadius) {
		double depth = Math.min(Math.max(120.0, zoneRadius * 0.35), 360.0);
		return Math.max(20.0, zoneRadius - depth);
	}

	/**
	 * Пять точек рейда — вокруг узла, а не вдоль радиуса к ядру. Узлы стоят в 120–360 блоках
	 * внутрь от края, и прежние 0.32/0.62·r от точки узла выносили алтарь и якоря ЗА границу
	 * зоны (у R=3000 третий якорь уходил на 1.43R), а ломать якорь можно только изнутри —
	 * значит финал рейда не срабатывал никогда.
	 */
	static java.util.List<double[]> nodeSpots(Anomaly anomaly, double cx, double cz, double r) {
		java.util.List<double[]> spots = new java.util.ArrayList<>(5);
		spots.add(new double[]{cx, cz});
		double angle = (anomaly.id * 2.399963229728653) % (Math.PI * 2.0);
		double base = Math.max(10.0, Math.min(28.0, r * 0.02));
		// алтарь — в 10–28 блоках по одному лучу, якоря — кольцом в 1.6 раза дальше
		spots.add(new double[]{cx + Math.cos(angle) * base, cz + Math.sin(angle) * base});
		for (int i = 0; i < 3; i++) {
			double a = angle + Math.PI * 0.5 + i * Math.PI * 2.0 / 3.0;
			spots.add(new double[]{cx + Math.cos(a) * base * 1.6, cz + Math.sin(a) * base * 1.6});
		}
		return spots;
	}

	/** Итог коллапса: сработал ли он и где награда (null — места не нашлось). */
	public record Collapse(boolean done, BlockPos reward) {
	}

	/** Отладочная команда: обрушить зону так же, как третий сломанный якорь. */
	public static Collapse collapseNow(ServerLevel level, Anomaly anomaly) {
		if (!AnomalyRules.isOverworld(level) || !AnomalyRules.activePoint(level, anomaly.node_cx, anomaly.node_cz)) {
			return new Collapse(false, null);
		}
		if (anomaly.remnant || !anomaly.nodes_placed) {
			return new Collapse(false, null);
		}
		return new Collapse(true, collapse(level, anomaly, null));
	}

	/**
	 * Строка для /anomaly nodes: где узлы, поставлены ли они и сколько якорей сломано.
	 * ✓ — узел поставлен, × — ещё нет (чанк загружен, место занято или не найдено), ? — чанк не загружен,
	 * · — якорь сломан. У кладовой дополнительно проверяется сам блок: её могли разобрать.
	 */
	public static String describe(ServerLevel level, Anomaly anomaly, double px, double pz) {
		if (!anomaly.nodes_placed && !anomaly.node_altar_ok && anomaly.anchors_placed == 0) {
			return "#" + anomaly.id + ": узлы не поставлены — подойди к ядру ближе " + Math.round(REACH)
					+ " блоков или /anomaly nodes spawn";
		}
		BlockPos cache = blockPos(anomaly.node_cx, anomaly.node_cy, anomaly.node_cz);
		double[] altar = nodeSpots(anomaly, anomaly.node_cx, anomaly.node_cz, anomaly.node_r).get(1);
		int broken = Integer.bitCount(anomaly.anchors_broken);
		StringBuilder anchors = new StringBuilder();
		int standing = 0;
		for (int i = 0; i < 3; i++) {
			double[] anchor = anchorSpot(anomaly, i);
			int bit = 1 << i;
			boolean chunk = loaded(level, anchor[0], anchor[1]);
			if ((anomaly.anchors_broken & bit) != 0) {
				anchors.append('·');
			} else if ((anomaly.anchors_placed & bit) != 0) {
				anchors.append('✓');
				standing++;
			} else {
				anchors.append(chunk ? '×' : '?');
			}
		}
		return "#" + anomaly.id + " узлы: кладовая " + coord(cache)
				+ " " + (anomaly.node_cache_ok ? mark(level, cache, Blocks.CHEST) : loaded(level, anomaly.node_cx, anomaly.node_cz) ? "×" : "?")
				+ " (" + blocks(Math.hypot(anomaly.node_cx - px, anomaly.node_cz - pz)) + ")"
				+ " · алтарь " + coord(altar[0], altar[1]) + " "
				+ (anomaly.node_altar_ok ? "✓" : loaded(level, altar[0], altar[1]) ? "×" : "?")
				+ " · якоря " + anchors + " (" + standing + "/3 стоят)"
				+ (broken >= 3 ? " · схлопнута" : "");
	}

	private static boolean loaded(ServerLevel level, double x, double z) {
		return level != null && AnomalyChunks.loaded(level, (int) Math.floor(x) >> 4,
				(int) Math.floor(z) >> 4);
	}

	/**
	 * Алтарь берёт плату остатком, поэтому у потолка он закрыт: иначе плата упирается в потолок,
	 * стоит ноль и редкое льётся без предела. Оставляем место на полную плату (до 3 ч).
	 */
	static boolean canTrade(double hours, double cap) {
		return Double.isFinite(hours) && Double.isFinite(cap) && cap > PAY_MAX && hours <= cap - PAY_MAX;
	}

	/** ✓ стоит, × на месте узла другой блок, ? чанк не загружен — проверять нечего. */
	private static String mark(ServerLevel level, BlockPos pos, Block block) {
		if (level == null || !AnomalyChunks.loaded(level, pos.getX() >> 4, pos.getZ() >> 4)) {
			return "?";
		}
		return level.getBlockState(pos).is(block) ? "✓" : "×";
	}

	private static BlockPos blockPos(double x, double y, double z) {
		return new BlockPos((int) Math.floor(x), (int) Math.round(y), (int) Math.floor(z));
	}

	private static String coord(BlockPos pos) {
		return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
	}

	private static String coord(double x, double z) {
		return (int) Math.floor(x) + ", " + (int) Math.floor(z);
	}

	private static String blocks(double value) {
		return value >= 1000.0 ? String.format(java.util.Locale.ROOT, "%.1fк", value / 1000.0)
				: String.valueOf(Math.round(value));
	}
}









