package piratepat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketConditionAPI;
import com.fs.starfarer.api.impl.campaign.command.WarSimScript;
import com.fs.starfarer.api.impl.campaign.econ.RecentUnrest;
import com.fs.starfarer.api.impl.campaign.econ.ShippingDisruption;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.loading.IndustrySpecAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel.PirateBaseTier;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseManager;
import com.fs.starfarer.api.impl.campaign.intel.raid.RaidIntel;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.WeightedRandomPicker;

/**
 * Replaces the vanilla PirateBaseManager with the war chest economy. Extends
 * it (and takes over its memory key) so every vanilla code path that consults
 * PirateBaseManager.getInstance() - base tier tables, raid grace period,
 * Tuning.getDaysSinceStart() - keeps working unchanged.
 *
 * Differences from vanilla:
 * - Bases are PURCHASED from the war chest (cost rises per operating base)
 *   instead of maintained at a fixed 2-3 count. No chest, no new bases.
 * - Destroying a base does NOT make future bases spawn at higher tiers
 *   (vanilla's numDestroyed * 200 days rule is dropped); the vanilla 6-18
 *   month respawn freeze after a kill is kept.
 * - The station itself scales with base tier: tier 4 is a Battlestation and
 *   tier 5 a Star Fortress (vanilla never builds past an Orbital Station).
 */
public class PatronageBaseManager extends PirateBaseManager {

	public static Logger log = Global.getLogger(PatronageBaseManager.class);

	public static final String DEFENSE_MOD_ID = "piratepat_def";

	protected IntervalUtil econInterval = new IntervalUtil(25f, 35f);
	protected IntervalUtil spawnInterval = new IntervalUtil(CHECK_DAYS * 0.75f, CHECK_DAYS * 1.25f);
	protected IntervalUtil plunderInterval = new IntervalUtil(4f, 6f);

	// transient: rebuilt each load. Tracks disruption timeLeft per market to
	// detect fresh disruptions; baselined suppresses crediting on the first
	// poll after a load (so pre-existing disruptions aren't re-counted).
	protected transient Map<String, Float> lastDisruptionSeen;
	protected transient boolean plunderBaselined;

	// transient: false after every load, so patrol scaling is re-applied on
	// the first frame instead of waiting for the monthly tick
	protected transient boolean defensesApplied;

	// faction strikes on bases: the one operation in progress, when each
	// faction last sent one (faction id -> clock timestamp), and kills claimed
	// by a strike but not yet booked (base market id -> faction name)
	protected BaseStrikeIntel activeStrike;
	protected Map<String, Long> strikeCooldowns = new HashMap<String, Long>();
	protected Map<String, String> strikeKills = new HashMap<String, String>();

	// retaliation: raids already booked as a grievance (each raid counts
	// once), and the grudges themselves, keyed by the raided faction's id:
	// which base raided it, when, and which system was hit
	protected List<RaidIntel> grievanceRaids = new ArrayList<RaidIntel>();
	protected Map<String, String> retaliationBase = new HashMap<String, String>();
	protected Map<String, Long> retaliationSince = new HashMap<String, Long>();
	protected Map<String, String> retaliationFor = new HashMap<String, String>();

	/**
	 * XStream skips constructors and field initializers when loading a save,
	 * so any field added after a save was created comes back null. Guard
	 * everything; also replicates the parent classes' readResolve guards,
	 * since defining this here shadows theirs.
	 */
	protected Object readResolve() {
		if (randomBase == null) randomBase = new java.util.Random();
		if (random == null) random = new java.util.Random();
		if (econInterval == null) econInterval = new IntervalUtil(25f, 35f);
		if (spawnInterval == null) spawnInterval = new IntervalUtil(CHECK_DAYS * 0.75f, CHECK_DAYS * 1.25f);
		if (plunderInterval == null) plunderInterval = new IntervalUtil(4f, 6f);
		if (trackedRaids == null) trackedRaids = new ArrayList<RaidIntel>();
		if (strikeCooldowns == null) strikeCooldowns = new HashMap<String, Long>();
		if (strikeKills == null) strikeKills = new HashMap<String, String>();
		if (grievanceRaids == null) grievanceRaids = new ArrayList<RaidIntel>();
		if (retaliationBase == null) retaliationBase = new HashMap<String, String>();
		if (retaliationSince == null) retaliationSince = new HashMap<String, Long>();
		if (retaliationFor == null) retaliationFor = new HashMap<String, String>();
		lastDisruptionSeen = new HashMap<String, Float>();
		plunderBaselined = false;
		return this;
	}

	public static PatronageBaseManager get() {
		PirateBaseManager instance = PirateBaseManager.getInstance();
		if (instance instanceof PatronageBaseManager) return (PatronageBaseManager) instance;
		return null;
	}

	@Override
	protected int getMinConcurrent() {
		return 0;
	}

	@Override
	protected int getMaxConcurrent() {
		return PiratePatConfig.maxBases();
	}

	@Override
	public void advance(float amount) {
		float days = Global.getSector().getClock().convertToDays(amount);

		// advance the bases we manage; drop the dead ones
		List<EveryFrameScript> remove = new ArrayList<EveryFrameScript>();
		for (EveryFrameScript event : active) {
			event.advance(amount);
			if (event.isDone()) remove.add(event);
		}
		for (EveryFrameScript event : remove) {
			if (!(event instanceof PirateBaseIntel)) continue;
			PirateBaseIntel base = (PirateBaseIntel) event;
			// a faction strike claims the kill unless the player got there first
			String struckBy = base.getMarket() != null
					? strikeKills.remove(base.getMarket().getId()) : null;
			if (!PiratePatConfig.enabled()) continue;

			String systemName = base.getSystem() != null
					? base.getSystem().getNameWithLowercaseTypeShort() : "unknown system";
			boolean byPlayer = base instanceof PatronageBaseIntel
					&& ((PatronageBaseIntel) base).wasDestroyedByPlayer();
			if (struckBy != null && !byPlayer) {
				PiratePatData.reportBaseDestroyedByFaction(systemName, struckBy);
			} else {
				PiratePatData.reportBaseDestroyed(systemName);
			}
		}
		active.removeAll(remove);

		applyStationScaling();
		if (!defensesApplied) { // once per load, so a changed setting lands at once
			defensesApplied = true;
			applyDefenseScaling();
		}

		econInterval.advance(days);
		if (econInterval.intervalElapsed()) {
			if (PiratePatConfig.enabled()) {
				float income = PiratePatConfig.incomePerBasePerMonth() * getActiveCount();
				PiratePatData.addPassiveIncome(income);
				UnderworldTithe.collectMonthly(getActiveCount());
				PiratePatData.decayNetTrade();
				PiratePatData.flushPlunderLedger();
				considerBaseStrike();
			}
			applyDefenseScaling();
		}

		plunderInterval.advance(days);
		if (plunderInterval.intervalElapsed()) {
			if (PiratePatConfig.enabled() && PiratePatConfig.plunderEnabled()) {
				pollShippingDisruptions();
			}
			// every few days, so a raided faction answers promptly
			if (PiratePatConfig.enabled() && PiratePatConfig.strikesEnabled()
					&& PiratePatConfig.strikeRetaliation()) {
				noteRaidGrievances();
				considerRetaliation();
			}
		}

		spawnInterval.advance(days);
		if (spawnInterval.intervalElapsed()) {
			if (PiratePatConfig.enabled()) {
				trackAdoptedBaseRaids();
				checkBasePurchase();
			}
		}
	}

	protected List<RaidIntel> trackedRaids = new ArrayList<RaidIntel>();

	/**
	 * Credits spoils for a successful raid and sends a notification that
	 * spells out the consequences: what flowed into the war chest, and what
	 * the raid did to each raided colony (the recent-unrest stability hit,
	 * read directly off the markets moments after the raid resolves).
	 */
	public static void settleSuccessfulRaid(StarSystemAPI target, FactionAPI pirateFaction, float fp) {
		float spoils = fp * PiratePatConfig.raidCostPerFP() * PiratePatConfig.raidReturnCostFraction();
		String targetName = "hostile worlds";
		List<MarketAPI> raided = new ArrayList<MarketAPI>();
		if (target != null) {
			targetName = target.getNameWithNoType();
			for (MarketAPI curr : Misc.getMarketsInLocation(target)) {
				if (pirateFaction != null && curr.getFaction().isHostileTo(pirateFaction)) {
					raided.add(curr);
					spoils += curr.getSize() * PiratePatConfig.raidReturnPerMarketSize();
				}
			}
		}
		PiratePatData.addRaidReturn(spoils, targetName);

		MessageIntel msg = new MessageIntel();
		msg.addLine("Pirate raid profits flow to the war chest", Misc.getNegativeHighlightColor());
		msg.addLine(BaseIntelPlugin.BULLET + "Spoils from " + targetName + ": %s",
				Misc.getTextColor(),
				new String[] { "+" + Misc.getDGSCredits(spoils) },
				Misc.getHighlightColor());
		for (MarketAPI market : raided) {
			int penalty = RecentUnrest.getPenalty(market);
			if (penalty > 0) {
				msg.addLine(BaseIntelPlugin.BULLET + market.getName() + ": stability %s",
						Misc.getTextColor(),
						new String[] { "-" + penalty },
						Misc.getNegativeHighlightColor());
			} else {
				msg.addLine(BaseIntelPlugin.BULLET + market.getName() + " raided", Misc.getTextColor());
			}
		}
		if (pirateFaction != null) msg.setIcon(pirateFaction.getCrest());
		Global.getSector().getCampaignUI().addMessage(msg, MessageClickAction.INTEL_TAB);
	}

	/**
	 * PatronageBaseIntel handles its own raid ledger via overrides, but
	 * adopted vanilla bases launch raids through unmodified vanilla code.
	 * Catch those raids here: debit what the chest can cover at launch
	 * (vanilla bases can't be stopped by poverty - they're grandfathered),
	 * credit spoils on success, count defeats.
	 */
	protected void trackAdoptedBaseRaids() {
		List<MarketAPI> adoptedMarkets = new ArrayList<MarketAPI>();
		for (PirateBaseIntel base : getBases()) {
			if (base instanceof PatronageBaseIntel) continue;
			if (base.getMarket() != null) adoptedMarkets.add(base.getMarket());
		}

		if (!adoptedMarkets.isEmpty()) {
			for (IntelInfoPlugin intel : Global.getSector().getIntelManager().getIntel(RaidIntel.class)) {
				RaidIntel raid = (RaidIntel) intel;
				if (trackedRaids.contains(raid)) continue;
				if (raid.isEnding() || raid.isEnded()) continue;
				if (raid.getAssembleStage() == null) continue;

				boolean ours = false;
				for (MarketAPI source : raid.getAssembleStage().getSources()) {
					if (adoptedMarkets.contains(source)) {
						ours = true;
						break;
					}
				}
				if (!ours) continue;

				float cost = raid.getAssembleStage().getOrigSpawnFP() * PiratePatConfig.raidCostPerFP();
				PiratePatData.spendUpTo(cost, "Raiders draw on the war chest");
				PiratePatData.incrRaidsLaunched();
				trackedRaids.add(raid);
			}
		}

		Iterator<RaidIntel> iter = trackedRaids.iterator();
		while (iter.hasNext()) {
			RaidIntel raid = iter.next();
			if (!raid.isEnding() && !raid.isEnded()) continue;
			iter.remove();

			if (raid.isSucceeded()) {
				float fp = raid.getAssembleStage() != null
						? raid.getAssembleStage().getOrigSpawnFP() : 0f;
				settleSuccessfulRaid(raid.getSystem(), raid.getFaction(), fp);
			} else if (raid.isFailed()) {
				PiratePatData.incrRaidsDefeated();
			}
		}
	}

	/**
	 * Post-destruction rebuild pause, in spawn-checks, scaled by wealth: a
	 * flush chest regroups near the minimum, an empty one near the maximum.
	 * Reference is the cost of a top-tier base, so "flush" means "could fund
	 * a stronghold." Applied as a live cap, so it retroactively shortens an
	 * over-long pause (e.g. a legacy vanilla freeze) once the chest is rich.
	 */
	protected int wealthScaledFreezeChecks() {
		float ref = Math.max(1f, PiratePatConfig.tierCost(5));
		float wealthRatio = Math.min(1f, PiratePatData.getChest() / ref);
		float maxM = PiratePatConfig.rebuildFreezeMaxMonths();
		float minM = PiratePatConfig.rebuildFreezeMinMonths();
		float months = maxM - (maxM - minM) * wealthRatio;
		return Math.max(0, Math.round(months * 30f / CHECK_DAYS));
	}

	protected void checkBasePurchase() {
		// post-destruction rebuild pause, capped to a wealth-scaled maximum
		int freezeCap = wealthScaledFreezeChecks();
		if (numSpawnChecksToSkip > freezeCap) numSpawnChecksToSkip = freezeCap;
		if (numSpawnChecksToSkip > 0) {
			numSpawnChecksToSkip--;
			return;
		}
		// vanilla skips half its spawn checks; keeps timing organic
		if (random.nextFloat() < CHECK_PROB) return;

		if (getActiveCount() >= PiratePatConfig.maxBases()) return;

		PurchasePlan plan = getPurchasePlan();
		if (plan.saving) return;

		StarSystemAPI system = pickSystemForPirateBase();
		if (system == null) return;

		String factionId = pickPirateFaction();
		if (factionId == null) return;

		PirateBaseTier tier = PirateBaseTier.values()[plan.tierOrdinal];
		PatronageBaseIntel intel = new PatronageBaseIntel(system, factionId, tier);
		if (intel.isDone() || intel.isEnding()) return;

		PiratePatData.trySpend(plan.cost, "The underworld commissions a tier-"
				+ (plan.tierOrdinal + 1) + " base of operations");
		PiratePatData.incrBasesPurchased();
		addActive(intel);

		if (PiratePatConfig.debugLogging()) {
			log.info("Purchased tier-" + (plan.tierOrdinal + 1) + " pirate base in "
					+ system.getName() + " for " + (int) plan.cost
					+ (plan.recovery ? " (recovery)" : " (investment)"));
		}
	}

	/**
	 * Approximate months until the post-destruction respawn freeze lifts.
	 * Checks tick every ~10 game-days, so months ~= checks * 10 / 30.
	 */
	public int getSpawnFreezeMonthsRemaining() {
		// reflect the live wealth cap so the intel shows the real wait, not a
		// stale over-long value that hasn't been capped down by a check yet
		int checks = Math.min(numSpawnChecksToSkip, wealthScaledFreezeChecks());
		if (checks <= 0) return 0;
		return Math.max(1, Math.round(checks * CHECK_DAYS / 30f));
	}

	/** What the underworld intends to build next, and whether it can yet. */
	public static class PurchasePlan {
		public int tierOrdinal; // 0-based (0 = tier 1)
		public float cost;
		public boolean saving;   // wants it, can't afford it yet
		public boolean recovery; // rebuilding footing vs investing upward
	}

	/**
	 * The pirates' building doctrine, decided by circumstance each check:
	 *
	 * RECOVERY (below the configured base count): income first - buy the best
	 * tier affordable while reserving enough for one more starter base, so a
	 * poor underworld gets two wrecks earning, while a rich one recovers with
	 * strongholds immediately.
	 *
	 * INVESTMENT (at or above it): quality - aspire to one tier above the
	 * current best (capped at 5) and save until affordable; no cheap filler.
	 *
	 * No pacing beyond affordability: a flush chest chains builds every check.
	 */
	public PurchasePlan getPurchasePlan() {
		PurchasePlan plan = new PurchasePlan();
		int bases = getActiveCount();
		float chest = PiratePatData.getChest();
		plan.recovery = bases < PiratePatConfig.recoveryBases();

		if (plan.recovery) {
			float reserve = (bases + 1 < PiratePatConfig.recoveryBases())
					? PiratePatConfig.tierCost(0) : 0f;
			float budget = chest - reserve;
			int best = -1;
			for (int t = 0; t <= 4; t++) {
				if (PiratePatConfig.tierCost(t) <= budget) best = t;
			}
			if (best < 0) {
				plan.tierOrdinal = 0;
				plan.cost = PiratePatConfig.tierCost(0);
				plan.saving = true;
			} else {
				plan.tierOrdinal = best;
				plan.cost = PiratePatConfig.tierCost(best);
				plan.saving = false;
			}
		} else {
			int highest = 0;
			for (PirateBaseIntel base : getBases()) {
				highest = Math.max(highest, base.getTier().ordinal());
			}
			plan.tierOrdinal = Math.min(4, highest + 1);
			plan.cost = PiratePatConfig.tierCost(plan.tierOrdinal);
			plan.saving = chest < plan.cost;
		}
		return plan;
	}

	/**
	 * Vanilla tier table by campaign time, WITHOUT the vanilla rule that adds
	 * 200 days per destroyed base - in this economy, killing a base destroys
	 * the pirates' investment rather than teaching them to build better ones.
	 * Routes to the purchase-plan doctrine so any stray caller agrees with
	 * what checkBasePurchase would actually build.
	 */
	@Override
	protected PirateBaseTier pickTier() {
		return PirateBaseTier.values()[getPurchasePlan().tierOrdinal];
	}

	/**
	 * Adopt raiding bases that already exist in the save (vanilla-spawned, or
	 * ours after a reload) so this manager advances and counts them. Bases
	 * from PlayerRelatedPirateBaseManager (colony-crisis flavor bases) are
	 * left alone.
	 */
	public void adoptExistingBases() {
		for (IntelInfoPlugin intel : Global.getSector().getIntelManager().getIntel(PirateBaseIntel.class)) {
			PirateBaseIntel base = (PirateBaseIntel) intel;
			if (base.isEnding() || base.isEnded()) continue;
			if (base.isTargetPlayerColoniesOnly()) continue;
			if (active.contains(base)) continue;
			addActive(base);
			if (PiratePatConfig.debugLogging()) {
				log.info("Adopted existing pirate base in " + base.getSystem().getName());
			}
		}
	}

	/** The operating (raiding) bases this manager runs. */
	public List<PirateBaseIntel> getBases() {
		List<PirateBaseIntel> result = new ArrayList<PirateBaseIntel>();
		for (EveryFrameScript s : active) {
			if (s instanceof PirateBaseIntel) {
				PirateBaseIntel base = (PirateBaseIntel) s;
				if (!base.isEnding() && !base.isEnded()) result.add(base);
			}
		}
		return result;
	}

	/**
	 * Pirates preying on trade shipping is plunder, and plunder funds the war
	 * chest. Polls every colony sector-wide for shipping disruptions; a fresh
	 * disruption (its timeLeft rose since the last poll) credits the chest by
	 * the colony's size times the pirate-attributable fraction. No per-event
	 * ledger line - the pending total is summarized monthly.
	 *
	 * Cheap: the full scan only null-checks a condition; the pirate-strength
	 * computation runs only for markets actually disrupted (a couple dozen
	 * sector-wide at most), and the whole poll fires on a ~5-day game-time
	 * interval, so time compression never multiplies it.
	 */
	protected void pollShippingDisruptions() {
		if (lastDisruptionSeen == null) lastDisruptionSeen = new HashMap<String, Float>();
		Set<String> stillDisrupted = new HashSet<String>();
		float rate = PiratePatConfig.plunderPerDisruptionPerSize();

		for (MarketAPI market : Global.getSector().getEconomy().getMarketsCopy()) {
			MarketConditionAPI mc = market.getCondition(Conditions.SHIPPING_DISRUPTION);
			if (mc == null || !(mc.getPlugin() instanceof ShippingDisruption)) continue;
			float timeLeft = ((ShippingDisruption) mc.getPlugin()).getDisruptionTimeLeft();
			if (timeLeft <= 0f) continue;

			String id = market.getId();
			stillDisrupted.add(id);
			Float last = lastDisruptionSeen.get(id);
			lastDisruptionSeen.put(id, timeLeft);

			// suppress crediting on the first poll after a load
			if (!plunderBaselined) continue;
			// fresh if newly disrupted, or timeLeft jumped up (reset to ~120)
			boolean fresh = (last == null) || (timeLeft > last + 1f);
			if (!fresh) continue;

			float pf = pirateFractionOfDanger(market);
			if (pf <= 0f) continue;
			PiratePatData.addPlunder(rate * market.getSize() * pf);
		}

		// forget markets no longer disrupted so the map stays small
		lastDisruptionSeen.keySet().retainAll(stillDisrupted);
		plunderBaselined = true;
	}

	/**
	 * How much of the danger around a colony is the pirates' doing. A pirate
	 * activity condition (only applied by a pirate base targeting the system)
	 * is full attribution; otherwise the pirate share of local enemy strength.
	 */
	protected float pirateFractionOfDanger(MarketAPI market) {
		StarSystemAPI system = market.getStarSystem();
		if (system == null) return 0f;
		if (market.hasCondition(Conditions.PIRATE_ACTIVITY)) return 1f;

		FactionAPI pirates = Global.getSector().getFaction(Factions.PIRATES);
		FactionAPI owner = market.getFaction();
		if (pirates == null || owner == null) return 0f;
		if (!pirates.isHostileTo(owner)) return 0f;

		float pirateStr = WarSimScript.getFactionStrength(pirates, system);
		if (pirateStr <= 0f) return 0f;
		float enemyStr = WarSimScript.getEnemyStrength(owner, system);
		if (enemyStr <= pirateStr) return 1f;
		return pirateStr / enemyStr;
	}

	// ------------------------------------------------------------------
	// Faction strikes on pirate bases
	// ------------------------------------------------------------------

	/** A strike some faction could mount right now. */
	protected static class StrikePlan {
		FactionAPI faction;
		PirateBaseIntel base;
		List<MarketAPI> sources;
		float fp;
		// for the debug log
		float strPerFP, defense, fleetStr, stationStr, neededFP, availableFP;
	}

	/** Rough fleet points of a light / medium / heavy patrol, before the market's fleet-size multiplier. */
	protected static final float PATROL_FP_LIGHT = 20f;
	protected static final float PATROL_FP_MEDIUM = 37f;
	protected static final float PATROL_FP_HEAVY = 62f;
	/** A strike draws on at most this many of a faction's military markets. */
	protected static final int STRIKE_MAX_SOURCES = 3;

	/** Called by a strike when the base it was sent against has fallen. */
	public void noteStrikeKill(PirateBaseIntel base, FactionAPI faction) {
		if (base == null || base.getMarket() == null || faction == null) return;
		strikeKills.put(base.getMarket().getId(), faction.getDisplayName());
	}

	/**
	 * Once a month, maybe: a faction whose colonies a base is preying on sends
	 * its military to destroy that base. One operation at a time sector-wide.
	 *
	 * Who: any faction with a colony in the system the base is currently
	 * targeting, provided it is hostile to the base's faction, is not the
	 * player, not pirates, not a machine faction, and has not sent a strike
	 * within the cooldown.
	 *
	 * Whether it can: the strike is sized to what the base actually has -
	 * station, garrison and patrols, so a Star Fortress calls for several
	 * times the force a tier-1 wreck does - and the faction's military
	 * markets must be able to field that much. A faction that can't, doesn't
	 * try; a minor power simply has to live with a fortress on its doorstep.
	 */
	protected void considerBaseStrike() {
		if (!PiratePatConfig.strikesEnabled()) return;
		if (isStrikeUnderway()) return;
		if (random.nextFloat() >= PiratePatConfig.strikeChancePerMonth()) return;

		WeightedRandomPicker<StrikePlan> picker = new WeightedRandomPicker<StrikePlan>(random);
		for (PirateBaseIntel base : getBases()) {
			StarSystemAPI preyedOn = base.getTarget();
			if (preyedOn == null || base.getMarket() == null || base.getEntity() == null) continue;
			FactionAPI pirates = base.getMarket().getFaction();

			Set<String> seen = new HashSet<String>();
			for (MarketAPI victim : Misc.getMarketsInLocation(preyedOn)) {
				FactionAPI faction = victim.getFaction();
				if (victim.isHidden() || faction == null) continue;
				if (!seen.add(faction.getId())) continue;
				if (!canStrike(faction, pirates)) continue;

				StrikePlan plan = planStrike(faction, base);
				if (plan != null) picker.add(plan, 1f);
			}
		}

		StrikePlan plan = picker.pick();
		if (plan == null) {
			if (PiratePatConfig.debugLogging()) {
				log.info("Base strike roll passed, but no faction preyed on by a base has the means");
			}
			return;
		}
		launchStrike(plan, null);
	}

	/** True while a strike is organizing, en route or fighting. */
	protected boolean isStrikeUnderway() {
		if (activeStrike != null && !activeStrike.isEnding() && !activeStrike.isEnded()) return true;
		activeStrike = null;
		return false;
	}

	/**
	 * Sends a planned strike on its way. `raidedSystem` is set when it answers
	 * a raid (named in the intel and ledger), null for a strike on a base
	 * that has merely been preying on the faction. False if there was no
	 * route to the base.
	 */
	protected boolean launchStrike(StrikePlan plan, String raidedSystem) {
		BaseStrikeIntel strike = new BaseStrikeIntel(plan.faction, plan.sources, plan.base,
				plan.fp, raidedSystem);
		if (strike.isEnding() || strike.isEnded()) return false; // no route to the base

		activeStrike = strike;
		strikeCooldowns.put(plan.faction.getId(), Global.getSector().getClock().getTimestamp());
		String line = Misc.ucFirst(plan.faction.getDisplayName())
				+ " forces prepare a strike on the base in the "
				+ plan.base.getSystem().getNameWithLowercaseTypeShort();
		if (raidedSystem != null) line += ", answering the raid on the " + raidedSystem;
		PiratePatData.addLedger(line, 0f);

		if (PiratePatConfig.debugLogging()) {
			log.info("Base strike" + (raidedSystem != null ? " (retaliation)" : "") + ": "
					+ plan.faction.getId() + " -> " + plan.base.getMarket().getName()
					+ " (tier " + (plan.base.getTier().ordinal() + 1) + "), " + (int) plan.fp
					+ " FP (before fleet-size mult) from " + plan.sources.size() + " market(s); strength "
					+ (int) (plan.fp * plan.strPerFP) + " (" + String.format("%.2f", plan.strPerFP)
					+ "/FP) vs defense " + (int) plan.defense + " = pirate fleets "
					+ (int) plan.fleetStr + " + station " + (int) plan.stationStr
					+ "; needed " + (int) plan.neededFP + " FP, available " + (int) plan.availableFP
					+ " FP; ETA " + (int) strike.getETA() + " days");
		}
		return true;
	}

	/**
	 * Books every newly launched raid from a pirate base (war-chest or
	 * adopted vanilla) as a grudge held by each faction it is aimed at - the
	 * factions with colonies in the target system that would strike a base
	 * at all. A later raid by another base replaces an older grudge: the
	 * faction answers the most recent insult.
	 */
	protected void noteRaidGrievances() {
		Iterator<RaidIntel> seen = grievanceRaids.iterator();
		while (seen.hasNext()) {
			RaidIntel raid = seen.next();
			if (raid.isEnding() || raid.isEnded()) seen.remove();
		}

		Map<MarketAPI, PirateBaseIntel> baseByMarket = new HashMap<MarketAPI, PirateBaseIntel>();
		for (PirateBaseIntel base : getBases()) {
			if (base.getMarket() != null) baseByMarket.put(base.getMarket(), base);
		}
		if (baseByMarket.isEmpty()) return;

		long now = Global.getSector().getClock().getTimestamp();
		for (IntelInfoPlugin intel : Global.getSector().getIntelManager().getIntel(RaidIntel.class)) {
			RaidIntel raid = (RaidIntel) intel;
			if (raid instanceof BaseStrikeIntel) continue;
			if (raid.isEnding() || raid.isEnded()) continue;
			if (grievanceRaids.contains(raid)) continue;
			if (raid.getAssembleStage() == null) continue;

			PirateBaseIntel from = null;
			for (MarketAPI source : raid.getAssembleStage().getSources()) {
				from = baseByMarket.get(source);
				if (from != null) break;
			}
			if (from == null) continue;
			grievanceRaids.add(raid);

			StarSystemAPI target = raid.getSystem();
			if (target == null) continue;
			FactionAPI pirates = from.getMarket().getFaction();
			Set<String> factions = new HashSet<String>();
			for (MarketAPI victim : Misc.getMarketsInLocation(target)) {
				FactionAPI faction = victim.getFaction();
				if (victim.isHidden() || faction == null) continue;
				if (!factions.add(faction.getId())) continue;
				if (!isStrikeFaction(faction, pirates)) continue;

				retaliationBase.put(faction.getId(), from.getMarket().getId());
				retaliationSince.put(faction.getId(), now);
				retaliationFor.put(faction.getId(), target.getNameWithLowercaseTypeShort());
				if (PiratePatConfig.debugLogging()) {
					log.info("Retaliation owed: " + faction.getId() + " -> base "
							+ from.getMarket().getName() + " for the raid on " + target.getName());
				}
			}
		}
	}

	/**
	 * Answers the oldest standing grudge whose faction can field the force
	 * - no monthly roll and no cooldown, but still one strike at a time and
	 * still only with the means. A faction that can't afford it yet keeps the
	 * grudge until the window runs out; a grudge whose base is gone, or whose
	 * faction has made peace with the pirates, is dropped.
	 */
	protected void considerRetaliation() {
		if (retaliationBase.isEmpty() || isStrikeUnderway()) return;

		List<String> order = new ArrayList<String>(retaliationBase.keySet());
		java.util.Collections.sort(order, new java.util.Comparator<String>() {
			public int compare(String a, String b) {
				return Long.compare(since(a), since(b));
			}
		});

		for (String factionId : order) {
			if (Global.getSector().getClock().getElapsedDaysSince(since(factionId))
					> PiratePatConfig.retaliationWindowDays()) {
				dropGrievance(factionId);
				continue;
			}
			FactionAPI faction = Global.getSector().getFaction(factionId);
			PirateBaseIntel base = null;
			for (PirateBaseIntel curr : getBases()) {
				if (curr.getMarket() != null
						&& curr.getMarket().getId().equals(retaliationBase.get(factionId))) {
					base = curr;
					break;
				}
			}
			if (faction == null || base == null || base.isEnding() || base.isEnded()
					|| base.getEntity() == null
					|| !isStrikeFaction(faction, base.getMarket().getFaction())) {
				dropGrievance(factionId);
				continue;
			}

			StrikePlan plan = planStrike(faction, base);
			if (plan == null) {
				if (PiratePatConfig.debugLogging()) {
					log.info("Retaliation pending: " + factionId + " lacks the force for base "
							+ base.getMarket().getName() + " (tier " + (base.getTier().ordinal() + 1) + ")");
				}
				continue;
			}
			String raided = retaliationFor.get(factionId);
			dropGrievance(factionId);
			if (launchStrike(plan, raided)) return;
		}
	}

	protected long since(String factionId) {
		Long t = retaliationSince.get(factionId);
		return t != null ? t : 0L;
	}

	protected void dropGrievance(String factionId) {
		retaliationBase.remove(factionId);
		retaliationSince.remove(factionId);
		retaliationFor.remove(factionId);
	}

	/** Who would ever strike a pirate base: hostile to it, and not the player, pirates or machines. */
	protected boolean isStrikeFaction(FactionAPI faction, FactionAPI pirates) {
		if (faction.isPlayerFaction()) return false;
		if (Misc.isPirateFaction(faction)) return false;
		if (UnderworldTithe.isOutsideUnderworldEconomy(faction)) return false;
		return faction.isHostileTo(pirates);
	}

	protected boolean canStrike(FactionAPI faction, FactionAPI pirates) {
		if (!isStrikeFaction(faction, pirates)) return false;

		Long last = strikeCooldowns.get(faction.getId());
		if (last != null && Global.getSector().getClock().getElapsedDaysSince(last)
				< PiratePatConfig.strikeCooldownDays()) {
			return false;
		}
		return true;
	}

	/**
	 * Sizes a strike by `faction` against `base`, or returns null if the
	 * faction's military doesn't have the means. The force needed is the
	 * base's current defense strength times the configured margin; the force
	 * available is the committed fraction of the patrol strength of the
	 * faction's (up to three) strongest military markets.
	 */
	protected StrikePlan planStrike(FactionAPI faction, PirateBaseIntel base) {
		List<MarketAPI> military = new ArrayList<MarketAPI>();
		for (MarketAPI market : Misc.getFactionMarkets(faction)) {
			if (market.isHidden() || !market.isInEconomy()) continue;
			if (!Misc.isMilitary(market)) continue;
			if (market.getPrimaryEntity() == null || !market.getPrimaryEntity().isAlive()) continue;
			if (patrolFP(market) <= 0f) continue;
			military.add(market);
		}
		if (military.isEmpty()) return null;

		java.util.Collections.sort(military, new java.util.Comparator<MarketAPI>() {
			public int compare(MarketAPI a, MarketAPI b) {
				return Float.compare(patrolFP(b), patrolFP(a));
			}
		});
		while (military.size() > STRIKE_MAX_SOURCES) {
			military.remove(military.size() - 1);
		}

		float availableFP = 0f;
		for (MarketAPI market : military) {
			availableFP += patrolFP(market) * PiratePatConfig.strikeCommitFraction();
		}

		// fleet points -> strength the way raid routes are rated (quality,
		// fleet size and officer doctrine of the market the fleets sail from)
		float strPerFP = Math.max(0.1f, Misc.getAdjustedStrength(1f, military.get(0)));
		float neededFP = BaseStrikeIntel.defenseStrength(base)
				* PiratePatConfig.strikeStrengthMult() / strPerFP;
		if (neededFP <= 0f || availableFP < neededFP) return null;

		StrikePlan plan = new StrikePlan();
		plan.faction = faction;
		plan.base = base;
		plan.sources = military;
		// a little slack either way, so the outcome isn't a foregone conclusion
		plan.fp = Math.min(availableFP, neededFP * (0.85f + random.nextFloat() * 0.4f));
		plan.strPerFP = strPerFP;
		plan.defense = BaseStrikeIntel.defenseStrength(base);
		plan.stationStr = BaseStrikeIntel.stationStrength(base);
		plan.fleetStr = plan.defense - plan.stationStr;
		plan.neededFP = neededFP;
		plan.availableFP = availableFP;
		return plan;
	}

	/** Fleet points of patrols a military market keeps flying, before its fleet-size multiplier. */
	protected static float patrolFP(MarketAPI market) {
		float light = market.getStats().getDynamic().getMod(Stats.PATROL_NUM_LIGHT_MOD).computeEffective(0f);
		float medium = market.getStats().getDynamic().getMod(Stats.PATROL_NUM_MEDIUM_MOD).computeEffective(0f);
		float heavy = market.getStats().getDynamic().getMod(Stats.PATROL_NUM_HEAVY_MOD).computeEffective(0f);
		return Math.max(0f, light) * PATROL_FP_LIGHT
				+ Math.max(0f, medium) * PATROL_FP_MEDIUM
				+ Math.max(0f, heavy) * PATROL_FP_HEAVY;
	}

	/**
	 * Patrol fleets around a base. Vanilla already grows these with tier (a
	 * tier-5 base fields 4 light, 3 medium and 2 heavy patrols at +75% fleet
	 * size), so nothing is stacked on the patrol COUNTS any more - the war
	 * chest's money goes into the station instead (applyStationScaling). What
	 * is left is one optional knob on patrol fleet SIZE, 1.0 = vanilla.
	 *
	 * Always clears the extra medium/heavy patrols older versions of this mod
	 * added, which are saved on the market's stats and would otherwise never
	 * go away.
	 */
	protected void applyDefenseScaling() {
		boolean enabled = PiratePatConfig.enabled();
		for (PirateBaseIntel base : getBases()) {
			MarketAPI market = base.getMarket();
			if (market == null) continue;

			market.getStats().getDynamic().getMod(Stats.PATROL_NUM_MEDIUM_MOD).unmodifyFlat(DEFENSE_MOD_ID);
			market.getStats().getDynamic().getMod(Stats.PATROL_NUM_HEAVY_MOD).unmodifyFlat(DEFENSE_MOD_ID);

			int ord = base.getTier().ordinal(); // 0..4
			float sizeMult = 1f + (PiratePatConfig.patrolSizeTier5() - 1f) * ord / 4f;
			if (!enabled || Math.abs(sizeMult - 1f) < 0.001f) {
				market.getStats().getDynamic().getMod(Stats.COMBAT_FLEET_SIZE_MULT).unmodifyMult(DEFENSE_MOD_ID);
			} else {
				market.getStats().getDynamic().getMod(Stats.COMBAT_FLEET_SIZE_MULT)
						.modifyMult(DEFENSE_MOD_ID, sizeMult, "War chest funding");
			}
		}
	}

	/**
	 * How far up its station line a base of this tier is built: 0 = the
	 * line's first station (vanilla - every pirate base is an Orbital Station,
	 * with modules knocked out below tier 4), 1 = Battlestation, 2 = Star
	 * Fortress.
	 */
	public static int stationGradeForTier(int tierOrdinal) {
		if (!PiratePatConfig.enabled() || !PiratePatConfig.stationScaling()) return 0;
		if (tierOrdinal >= 4) return 2;
		if (tierOrdinal == 3) return 1;
		return 0;
	}

	/**
	 * Vanilla never builds a pirate base past an Orbital Station: tiers 1-3
	 * are that station with modules missing, tiers 4 and 5 are the same intact
	 * one. Here the top tiers get the real thing - tier 4 a Battlestation,
	 * tier 5 a Star Fortress, in whichever tech line the base rolled.
	 *
	 * Runs after the bases have advanced, so it simply corrects whatever
	 * station vanilla's own code just (re)built: a fresh purchase, a tier-up,
	 * a base from an older save, or the setting being switched. Covers adopted
	 * vanilla bases too. Swaps the same way vanilla's tier-up does (remove the
	 * industry, add the new one finished), and never while the station is in
	 * a fight.
	 */
	protected void applyStationScaling() {
		for (EveryFrameScript s : active) {
			if (!(s instanceof PirateBaseIntel)) continue;
			PirateBaseIntel base = (PirateBaseIntel) s;
			if (base.isEnding() || base.isEnded()) continue;
			MarketAPI market = base.getMarket();
			if (market == null) continue;

			Industry station = null;
			for (Industry curr : market.getIndustries()) {
				if (curr.getSpec().hasTag(Industries.TAG_STATION)) {
					station = curr;
					break;
				}
			}
			if (station == null) continue;

			String want = stationIdForGrade(station.getId(),
					stationGradeForTier(base.getTier().ordinal()));
			if (want == null || want.equals(station.getId())) continue;

			CampaignFleetAPI fleet = Misc.getStationFleet(market);
			if (fleet != null && fleet.getBattle() != null) continue;

			market.removeIndustry(station.getId(), null, false);
			market.addIndustry(want);
			Industry added = market.getIndustry(want);
			if (added != null) added.finishBuildingOrUpgrading();

			if (PiratePatConfig.debugLogging()) {
				log.info("Pirate base " + market.getName() + " (tier "
						+ (base.getTier().ordinal() + 1) + "): station " + station.getId()
						+ " -> " + want);
			}
		}
	}

	/**
	 * The industry id `grade` steps up the station line `currentId` belongs
	 * to, following the upgrade/downgrade links in industries.csv - so it
	 * works for the low-tech, midline and high-tech lines alike, and for any
	 * modded station a faction's pirate bases use. A line that stops short
	 * (no further upgrade) just yields its best station.
	 */
	protected static String stationIdForGrade(String currentId, int grade) {
		String id = currentId;
		for (int i = 0; i < 4; i++) {
			IndustrySpecAPI spec = industrySpecOrNull(id);
			if (spec == null) return currentId;
			String down = spec.getDowngrade();
			if (down == null || down.isEmpty() || industrySpecOrNull(down) == null) break;
			id = down;
		}
		for (int i = 0; i < grade; i++) {
			IndustrySpecAPI spec = industrySpecOrNull(id);
			if (spec == null) break;
			String up = spec.getUpgrade();
			if (up == null || up.isEmpty()) break;
			IndustrySpecAPI upSpec = industrySpecOrNull(up);
			if (upSpec == null || !upSpec.hasTag(Industries.TAG_STATION)) break;
			id = up;
		}
		return id;
	}

	protected static IndustrySpecAPI industrySpecOrNull(String id) {
		try {
			return Global.getSettings().getIndustrySpec(id);
		} catch (Throwable t) {
			return null;
		}
	}
}
