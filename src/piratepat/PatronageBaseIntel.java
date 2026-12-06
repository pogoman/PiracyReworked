package piratepat;

import java.util.List;
import java.util.Random;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetAssignment;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel.BountyResult;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel.BountyResultType;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseManager;
import com.fs.starfarer.api.impl.campaign.intel.events.PiracyRespiteScript;
import com.fs.starfarer.api.impl.campaign.intel.raid.PirateRaidActionStage;
import com.fs.starfarer.api.impl.campaign.intel.raid.PirateRaidAssembleStage;
import com.fs.starfarer.api.impl.campaign.intel.raid.RaidIntel;
import com.fs.starfarer.api.impl.campaign.intel.raid.RaidIntel.RaidStageStatus;
import com.fs.starfarer.api.impl.campaign.intel.raid.ReturnStage;
import com.fs.starfarer.api.impl.campaign.intel.raid.TravelStage;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission;
import com.fs.starfarer.api.impl.campaign.rulecmd.KantaCMD;
import com.fs.starfarer.api.util.Misc;

/**
 * A war-chest-funded pirate base. Behaves exactly like a vanilla base except
 * that its raids run on the ledger: launching costs the chest credits per
 * fleet point (a broke underworld doesn't sail), and a successful raid pays
 * spoils back into it. Repelled raids are a pure loss.
 */
public class PatronageBaseIntel extends PirateBaseIntel {

	public static final String GARRISON_FLAG = "$piratepat_garrison";
	/** Fleet points the garrison was raised at; absent on garrisons from older versions. */
	public static final String GARRISON_FP_KEY = "$piratepat_garrisonFP";

	protected StarSystemAPI lastRaidTarget = null;

	// broker commission riding on this base's next raid, if any; also a
	// raids-in-flight counter so a commission never launches while another
	// raid from this base is still out (its outcome report would be ambiguous)
	protected CommissionIntel commission = null;
	protected int raidsInFlight = 0;

	// transient: rebuilt each load; the garrison fleet itself persists in the
	// world and is re-found by flag, so these just gate spawn/respawn timing
	protected transient boolean garrisonSpawnedOnce;
	protected transient float garrisonRespawnElapsed;

	public PatronageBaseIntel(StarSystemAPI system, String factionId, PirateBaseTier tier) {
		super(system, factionId, tier);
	}

	@Override
	protected void advanceImpl(float amount) {
		super.advanceImpl(amount);
		if (!PiratePatConfig.enabled() || !PiratePatConfig.garrisonEnabled()) return;
		manageGarrison(Global.getSector().getClock().convertToDays(amount));
	}

	/**
	 * Keeps a tier-scaled defensive fleet stationed on the base. A brand-new
	 * base is defended at once (no sniping newborns); a destroyed garrison
	 * re-forms after a delay while the base stands. The fleet is found in the
	 * world by flag, so it survives save/load without duplicating.
	 */
	protected void manageGarrison(float days) {
		if (isEnding() || isEnded()) return;
		SectorEntityToken e = getEntity();
		if (e == null || e.getContainingLocation() == null) return;

		CampaignFleetAPI g = findGarrison();
		if (g != null) {
			garrisonSpawnedOnce = true;
			garrisonRespawnElapsed = 0f;
			// raised to a different strength than the settings (or the base's
			// tier) now call for - a garrison from an older version, a changed
			// setting, a tier-up: swap it for a right-sized one, but only out
			// of the player's sight and never mid-fight
			float raisedAt = g.getMemoryWithoutUpdate().getFloat(GARRISON_FP_KEY);
			if (Math.abs(raisedAt - garrisonFP()) >= 1f
					&& g.getBattle() == null && !g.isInCurrentLocation()) {
				g.getContainingLocation().removeEntity(g);
				spawnGarrison();
			}
			return;
		}
		if (!garrisonSpawnedOnce) { // fresh base: defend immediately
			garrisonSpawnedOnce = true;
			spawnGarrison();
			return;
		}
		garrisonRespawnElapsed += days;
		if (garrisonRespawnElapsed < PiratePatConfig.garrisonRespawnDays()) return;
		garrisonRespawnElapsed = 0f;
		spawnGarrison();
	}

	protected CampaignFleetAPI findGarrison() {
		SectorEntityToken e = getEntity();
		if (e == null || e.getContainingLocation() == null) return null;
		String id = getMarket().getId();
		for (CampaignFleetAPI f : e.getContainingLocation().getFleets()) {
			if (f.isAlive() && id.equals(f.getMemoryWithoutUpdate().getString(GARRISON_FLAG))) {
				return f;
			}
		}
		return null;
	}

	/** Fleet points the garrison of a base of this tier should be raised at. */
	protected float garrisonFP() {
		return PiratePatConfig.garrisonFPBase()
				+ getTier().ordinal() * PiratePatConfig.garrisonFPStep();
	}

	protected void spawnGarrison() {
		SectorEntityToken e = getEntity();
		if (e == null || e.getContainingLocation() == null) return;

		float fp = garrisonFP();
		if (fp <= 0f) return;
		int difficulty = Math.round(fp / 18f);
		if (difficulty < 1) difficulty = 1;
		if (difficulty > 20) difficulty = 20;

		FleetCreatorMission m = new FleetCreatorMission(new Random());
		m.beginFleet();
		m.createStandardFleet(difficulty, getMarket().getFactionId(), e.getLocationInHyperspace());
		m.triggerSetPirateFleet();
		m.triggerMakeLowRepImpact();
		m.triggerMakeHostileAndAggressive();

		CampaignFleetAPI fleet = m.createFleet();
		if (fleet == null) return;

		fleet.setName("Base Garrison");
		fleet.getMemoryWithoutUpdate().set(GARRISON_FLAG, getMarket().getId());
		fleet.getMemoryWithoutUpdate().set(GARRISON_FP_KEY, fp);
		e.getContainingLocation().addEntity(fleet);
		fleet.setLocation(e.getLocation().x, e.getLocation().y);
		fleet.addAssignment(FleetAssignment.ORBIT_AGGRESSIVE, e, Float.MAX_VALUE, "guarding the base");
	}

	protected void despawnGarrison() {
		CampaignFleetAPI g = findGarrison();
		if (g != null && g.getContainingLocation() != null) {
			g.getContainingLocation().removeEntity(g);
		}
	}

	@Override
	protected void notifyEnding() {
		super.notifyEnding();
		despawnGarrison();
	}

	/**
	 * Vanilla pays 40k-80k by tier (pirateBaseBounty1..5), a spread sized for
	 * a base that never grows past an Orbital Station. With a garrison and a
	 * Battlestation or Star Fortress at the top tiers a tier-5 base is several
	 * times the fight, so the bounty scales the same way the garrison does: a
	 * tier-1 figure plus a step per tier. Keeps vanilla's +/-10% jitter, 10k
	 * rounding, faction pick, rep change and 180-day duration.
	 */
	@Override
	protected void setBounty() {
		super.setBounty();
		if (bountyData == null) return; // no faction to post it
		if (!PiratePatConfig.enabled() || !PiratePatConfig.baseBountyScaling()) return;

		float base = PiratePatConfig.baseBountyTier1()
				+ getTier().ordinal() * PiratePatConfig.baseBountyPerTier();
		base *= 0.9f + (float) Math.random() * 0.2f;
		bountyData.baseBounty = (int) (base / 10000) * 10000;
	}

	/**
	 * Same as vanilla, but the pirate-activity intel this base issues for its
	 * target system is the respite-piercing variant.
	 */
	@Override
	public void updateTarget() {
		StarSystemAPI newTarget = pickTarget();
		if (newTarget == target) return;

		clearTarget();

		target = newTarget;
		monthsWithSameTarget = 0;

		if (target != null) {
			new PatronageActivityIntel(target, this);
		}
	}

	@Override
	public void startRaid(StarSystemAPI target, float raidFP) {
		if (!PiratePatConfig.enabled()) {
			super.startRaid(target, raidFP);
			return;
		}
		if (target == null) return;

		// replicate vanilla's pre-launch checks so the chest is never charged
		// for a raid that couldn't have launched anyway (except vanilla's
		// blanket refusal to raid the player - see canRaidPlayerColonies) -
		// and require at
		// least one target that's actually raid material: machine/outsider
		// factions (the Threat hive, Remnants...) hold nothing a fence can
		// move, and raiding them is suicide, not business
		boolean playerSystem = !Misc.getMarketsInLocation(target, Factions.PLAYER).isEmpty();
		if (playerSystem && !canRaidPlayerColonies()) return;
		boolean hasTargets = false;
		for (MarketAPI curr : Misc.getMarketsInLocation(target)) {
			if (UnderworldTithe.isOutsideUnderworldEconomy(curr.getFaction())) continue;
			if (curr.getFaction().isHostileTo(getFactionForUIColors())) {
				hasTargets = true;
				break;
			}
		}
		if (!hasTargets) return;

		float cost = raidFP * PiratePatConfig.raidCostPerFP();
		if (!PiratePatData.trySpend(cost, "A raid fleet is outfitted against "
				+ target.getNameWithNoType())) {
			PiratePatData.addLedger("A planned raid is scrapped - the war chest is empty", 0f);
			return;
		}

		lastRaidTarget = target;
		// detect whether the raid actually launched (super can still bail on
		// missing jump points) so in-flight tracking and stats stay honest
		// the chest paid for raidFP; the fleets that sail are sized up by tier
		float sailFP = raidFP * raidSizeScale();
		int before = Global.getSector().getIntelManager().getIntel(RaidIntel.class).size();
		if (playerSystem) {
			launchRaid(target, sailFP);
		} else {
			super.startRaid(target, sailFP);
		}
		int after = Global.getSector().getIntelManager().getIntel(RaidIntel.class).size();
		if (after > before) {
			raidsInFlight++;
			PiratePatData.incrRaidsLaunched();
		}
	}

	/**
	 * Vanilla refuses outright to raid a system holding a player colony ("that's
	 * handled by Colony Crises"), which is why a base preying on you only ever
	 * disrupts your shipping. Here your colonies are raided like anyone
	 * else's, on the same terms as everyone else: the colony has to be
	 * hostile to the base's faction, and four things still buy you peace -
	 * the setting, a standing deal with this base's commander, Kanta's
	 * Protection, and Piracy Respite for as long as it holds (the same
	 * piercing rule that governs pirate activity on your colonies).
	 */
	protected boolean canRaidPlayerColonies() {
		if (!PiratePatConfig.raidPlayerColonies()) return false;
		if (playerHasDealWithBaseCommander()) return false;
		if (KantaCMD.playerHasProtection()) return false;
		if (PiracyRespiteScript.get() != null && !PatronageActivityIntel.isPiercingActive()) return false;
		return true;
	}

	/**
	 * The body of vanilla's startRaid minus the early return for systems with
	 * player colonies (and with the jump-point check moved ahead of creating
	 * the raid, so a failed launch leaves nothing behind) - so a raid on the
	 * player is built from
	 * exactly the same stages, fleets and resolution as a raid on anyone else.
	 * Only used for player systems; everything else still goes through super.
	 */
	protected void launchRaid(StarSystemAPI target, float raidFP) {
		float successMult = 0.5f;

		JumpPointAPI gather = null;
		float min = Float.MAX_VALUE;
		List<JumpPointAPI> points = system.getEntities(JumpPointAPI.class);
		for (JumpPointAPI curr : points) {
			float dist = Misc.getDistance(entity.getLocation(), curr.getLocation());
			if (dist < min) {
				min = dist;
				gather = curr;
			}
		}

		SectorEntityToken raidJump = RouteLocationCalculator.findJumpPointToUse(
				getFactionForUIColors(), target.getCenter());
		if (gather == null || raidJump == null) return;

		RaidIntel raid = new RaidIntel(target, getFactionForUIColors(), this);

		PirateRaidAssembleStage assemble = new PirateRaidAssembleStage(raid, gather, this);
		assemble.addSource(market);
		assemble.setSpawnFP(raidFP);
		assemble.setAbortFP(raidFP * successMult);
		raid.addStage(assemble);

		TravelStage travel = new TravelStage(raid, gather, raidJump, false);
		travel.setAbortFP(raidFP * successMult);
		raid.addStage(travel);

		PirateRaidActionStage action = new PirateRaidActionStage(raid, target);
		action.setAbortFP(raidFP * successMult);
		raid.addStage(action);

		raid.addStage(new ReturnStage(raid));

		boolean shouldNotify = raid.shouldSendUpdate();
		Global.getSector().getIntelManager().addIntel(raid, !shouldNotify);
	}

	/** True once the base is gone, if it was the player who destroyed it. */
	public boolean wasDestroyedByPlayer() {
		return result != null && result.type != BountyResultType.END_OTHER;
	}

	/**
	 * A faction strike force has overrun the base while the player was
	 * elsewhere. Ends the base the way vanilla does when its station is
	 * destroyed by anyone but the player: no bounty, the "no longer
	 * operational" rumor, the rebuild pause.
	 */
	public void destroyedByStrike() {
		if (isEnding() || isEnded()) return;
		Misc.fadeAndExpire(entity);
		endAfterDelay();
		result = new BountyResult(BountyResultType.END_OTHER, 0, null);
		sendUpdateIfPlayerHasIntel(result, false);
		PirateBaseManager.getInstance().incrDestroyed();
		PirateBaseManager.markRecentlyUsedForBase(system);
	}

	/**
	 * How much bigger than vanilla's raid FP the fleets of this base's raids
	 * are, by tier. Raid fleets are built from the base market, so they also
	 * pick up whatever fleet-size multiplier the patrol setting puts on that
	 * market - that part is divided out, so raids and patrols are sized
	 * independently. Older versions doubled patrols AND raids at tier 5 with
	 * one market multiplier; patrols went back to vanilla, and this keeps the
	 * raids where they were.
	 */
	public float raidSizeScale() {
		if (!PiratePatConfig.enabled()) return 1f;
		float ord = getTier().ordinal() / 4f;
		float raid = 1f + (PiratePatConfig.raidSizeTier5() - 1f) * ord;
		float patrol = 1f + (PiratePatConfig.patrolSizeTier5() - 1f) * ord;
		if (raid <= 0f || patrol <= 0f) return 1f;
		return raid / patrol;
	}

	/** No commission while another raid is out - its report would be ambiguous. */
	public boolean canCarryCommission() {
		return commission == null && raidsInFlight == 0;
	}

	/**
	 * Launch a raid on behalf of a broker commission. The raid is a normal
	 * war-chest raid in every respect (launch cost, spoils, repel-ability);
	 * the commission just rides along and hears about the outcome.
	 */
	public boolean launchCommissionRaid(StarSystemAPI target, CommissionIntel c) {
		if (!canCarryCommission()) return false;
		commission = c;
		int before = raidsInFlight;
		startRaid(target, getRaidFP());
		if (raidsInFlight <= before) {
			commission = null;
			return false;
		}
		// hold the base's own raid roll until the commission raid resolves
		raidTimeoutMonths = Math.max(raidTimeoutMonths, 2);
		return true;
	}

	@Override
	public void notifyRaidEnded(RaidIntel raid, RaidStageStatus status) {
		// vanilla lengthens the base's raid timeout by the defeated raid's
		// size; judge it by the size the chest paid for, as before raids
		// were scaled up
		int timeoutBefore = raidTimeoutMonths;
		float scale = raidSizeScale();
		super.notifyRaidEnded(raid, status);
		if (raidTimeoutMonths > timeoutBefore && scale > 1f) {
			raidTimeoutMonths = timeoutBefore
					+ Math.max(1, Math.round((raidTimeoutMonths - timeoutBefore) / scale));
		}

		if (raidsInFlight > 0) raidsInFlight--;
		if (commission != null) {
			CommissionIntel c = commission;
			commission = null;
			c.reportRaidOutcome(status == RaidStageStatus.SUCCESS);
		}

		if (!PiratePatConfig.enabled()) return;

		if (status == RaidStageStatus.SUCCESS) {
			float fp = getBaseRaidFP();
			if (raid != null && raid.getAssembleStage() != null) {
				fp = raid.getAssembleStage().getOrigSpawnFP() / Math.max(0.1f, scale);
			}
			PatronageBaseManager.settleSuccessfulRaid(lastRaidTarget, getFactionForUIColors(), fp);
		} else {
			PiratePatData.incrRaidsDefeated();
		}
	}
}
