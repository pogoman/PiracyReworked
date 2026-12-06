package piratepat;

import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.ai.CampaignFleetAIAPI.ActionType;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.MilitaryResponseScript;
import com.fs.starfarer.api.impl.campaign.MilitaryResponseScript.MilitaryResponseParams;
import com.fs.starfarer.api.impl.campaign.command.WarSimScript;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteData;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteSegment;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.raid.ActionStage;
import com.fs.starfarer.api.impl.campaign.intel.raid.RaidIntel.RaidStageStatus;
import com.fs.starfarer.api.impl.campaign.procgen.themes.BaseAssignmentAI.FleetActionDelegate;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * The strike force is in the base's system and goes for the station.
 *
 * With the player nearby the fleets are real: a military response is called
 * on the base for both sides, the task forces converge on the station and
 * the base's defenders rally to it, and the base dies the ordinary way if
 * its station is destroyed. With the player elsewhere the engagement is
 * resolved the way vanilla resolves a raid - strike strength in the system
 * against the pirates' strength plus the station's - after the same
 * fortnight or so a punitive expedition takes.
 */
public class BaseStrikeActionStage extends ActionStage implements FleetActionDelegate {

	/** Days in-system before the strike force gives up and goes home. */
	public static final float GIVE_UP_DAYS = 45f;

	protected PirateBaseIntel base;
	protected List<MilitaryResponseScript> scripts = new ArrayList<MilitaryResponseScript>();
	protected boolean gaveOrders = true; // set to false in updateRoutes()
	protected boolean baseStoodOnArrival = false;
	protected float untilAutoresolve;

	public BaseStrikeActionStage(BaseStrikeIntel strike, PirateBaseIntel base) {
		super(strike);
		this.base = base;
		untilAutoresolve = 10f + 5f * (float) Math.random();
	}

	protected BaseStrikeIntel strike() {
		return (BaseStrikeIntel) intel;
	}

	@Override
	public void advance(float amount) {
		super.advance(amount);

		untilAutoresolve -= Misc.getDays(amount);

		if (!gaveOrders) {
			gaveOrders = true;
			removeMilScripts();
			if (strike().isBaseGone()) return;

			SectorEntityToken target = base.getEntity();
			FactionAPI defenders = base.getMarket().getFaction();
			// scripts are removed when the stage resolves; just outlast it
			float duration = GIVE_UP_DAYS + 30f;

			MilitaryResponseScript attack = new MilitaryResponseScript(new MilitaryResponseParams(
					ActionType.HOSTILE, "piratepat_strike_" + target.getId(),
					intel.getFaction(), target, 1f, duration));
			target.getContainingLocation().addScript(attack);
			scripts.add(attack);

			MilitaryResponseScript defend = new MilitaryResponseScript(new MilitaryResponseParams(
					ActionType.HOSTILE, "piratepat_defStrike_" + target.getId(),
					defenders, target, 1f, duration));
			target.getContainingLocation().addScript(defend);
			scripts.add(defend);
		}
	}

	protected void removeMilScripts() {
		if (scripts != null) {
			for (MilitaryResponseScript s : scripts) {
				s.forceDone();
			}
			scripts.clear();
		}
	}

	@Override
	protected void updateRoutes() {
		resetRoutes();

		baseStoodOnArrival = !strike().isBaseGone();
		if (!baseStoodOnArrival) return;

		gaveOrders = false;

		List<RouteData> routes = RouteManager.getInstance().getRoutesForSource(intel.getRouteSourceId());
		for (RouteData route : routes) {
			// first leg at the system center so fleets needn't spawn on top of the base
			route.addSegment(new RouteSegment(Math.min(5f, untilAutoresolve), base.getSystem().getCenter()));
			route.addSegment(new RouteSegment(1000f, base.getEntity()));
		}
	}

	@Override
	protected void updateStatus() {
		if (strike().isBaseGone()) {
			removeMilScripts();
			if (baseStoodOnArrival) {
				succeed();
			} else {
				// gone before the task force got there
				strike().setOutcome(BaseStrikeIntel.StrikeOutcome.CALLED_OFF);
				status = RaidStageStatus.FAILURE;
				giveReturnOrdersToStragglers(getRoutes());
			}
			return;
		}

		abortIfNeededBasedOnFP(true);
		if (status != RaidStageStatus.ONGOING) {
			removeMilScripts();
			return;
		}

		boolean inSpawnRange = RouteManager.isPlayerInSpawnRange(base.getEntity());
		if (!inSpawnRange && untilAutoresolve <= 0) {
			autoresolve();
			return;
		}

		if (elapsed > GIVE_UP_DAYS) {
			fail();
		}
	}

	protected void succeed() {
		status = RaidStageStatus.SUCCESS;
		strike().setOutcome(BaseStrikeIntel.StrikeOutcome.BASE_DESTROYED);
		PatronageBaseManager mgr = PatronageBaseManager.get();
		if (mgr != null) mgr.noteStrikeKill(base, intel.getFaction());
	}

	protected void fail() {
		status = RaidStageStatus.FAILURE;
		removeMilScripts();
		giveReturnOrdersToStragglers(getRoutes());
	}

	protected void autoresolve() {
		float str = WarSimScript.getFactionStrength(intel.getFaction(), base.getSystem());
		float defense = BaseStrikeIntel.defenseStrength(base);
		if (PiratePatConfig.debugLogging()) {
			float station = BaseStrikeIntel.stationStrength(base);
			PatronageBaseManager.log.info("Base strike resolved off-screen: " + intel.getFaction().getId()
					+ " strength " + (int) str + " vs defense " + (int) defense + " = pirate fleets "
					+ (int) (defense - station) + " + station " + (int) station + " at "
					+ base.getMarket().getName() + " -> " + (defense >= str ? "repelled" : "base destroyed"));
		}
		if (defense >= str) {
			fail();
			return;
		}

		destroyBase();
		removeMilScripts();
		if (strike().isBaseGone()) {
			succeed();
		} else {
			fail(); // shouldn't happen
		}
	}

	/**
	 * Ends the base without a battle having been fought. A war-chest base is
	 * told directly; an adopted vanilla base only listens to its station
	 * fleet, so that is despawned out from under it (OTHER, not
	 * DESTROYED_BY_BATTLE, since there is no battle to hand listeners).
	 * Either way the station industry is then removed, which takes the
	 * station fleet with it - an intact, invisible fortress must not be left
	 * orbiting the wreck.
	 */
	protected void destroyBase() {
		MarketAPI market = base.getMarket();
		if (base instanceof PatronageBaseIntel) {
			((PatronageBaseIntel) base).destroyedByStrike();
		} else {
			CampaignFleetAPI station = Misc.getStationFleet(market);
			if (station != null) station.despawn(FleetDespawnReason.OTHER, null);
		}
		if (!strike().isBaseGone()) return;

		Industry stationInd = Misc.getStationIndustry(market);
		if (stationInd != null) {
			market.removeIndustry(stationInd.getId(), null, false);
		}
	}

	@Override
	public void showStageInfo(TooltipMakerAPI info) {
		int curr = intel.getCurrentStage();
		int index = intel.getStageIndex(this);
		float opad = 10f;

		if (curr < index) return;

		BaseStrikeIntel.StrikeOutcome outcome = strike().getOutcome();
		if (status == RaidStageStatus.SUCCESS) {
			info.addPara("The strike force has destroyed the pirate base.", opad);
		} else if (status == RaidStageStatus.FAILURE) {
			if (outcome == BaseStrikeIntel.StrikeOutcome.CALLED_OFF) {
				info.addPara("The pirate base was gone before the strike force arrived.", opad);
			} else {
				info.addPara("The strike force has been beaten off by the base and its defenders.", opad);
			}
		} else if (curr == index) {
			info.addPara("The strike force is currently engaging the pirate base in the "
					+ intel.getSystem().getNameWithLowercaseType() + ".", opad);
		}
	}

	@Override
	public boolean isPlayerTargeted() {
		return false;
	}

	// --- FleetActionDelegate: assignment text only; nothing here raids a colony ---

	public boolean canRaid(CampaignFleetAPI fleet, MarketAPI market) {
		return false;
	}

	public String getRaidApproachText(CampaignFleetAPI fleet, MarketAPI market) {
		return "moving in on the pirate base";
	}

	public String getRaidActionText(CampaignFleetAPI fleet, MarketAPI market) {
		return "attacking the pirate base";
	}

	public void performRaid(CampaignFleetAPI fleet, MarketAPI market) {
	}

	public String getRaidPrepText(CampaignFleetAPI fleet, SectorEntityToken from) {
		return "orbiting " + from.getName();
	}

	public String getRaidInSystemText(CampaignFleetAPI fleet) {
		return "hunting pirates";
	}

	public String getRaidDefaultText(CampaignFleetAPI fleet) {
		return "travelling";
	}
}
