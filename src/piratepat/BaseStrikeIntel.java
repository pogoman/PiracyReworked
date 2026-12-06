package piratepat;

import java.awt.Color;
import java.util.List;
import java.util.Random;

import org.lwjgl.util.vector.Vector2f;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.command.WarSimScript;
import com.fs.starfarer.api.impl.campaign.fleets.RouteLocationCalculator;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteData;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.punitive.PEAssembleStage;
import com.fs.starfarer.api.impl.campaign.intel.punitive.PEReturnStage;
import com.fs.starfarer.api.impl.campaign.intel.punitive.PETravelStage;
import com.fs.starfarer.api.impl.campaign.intel.raid.BaseRaidStage;
import com.fs.starfarer.api.impl.campaign.intel.raid.RaidIntel;
import com.fs.starfarer.api.impl.campaign.intel.raid.RaidIntel.RaidDelegate;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * A faction's military going after the pirate base that has been preying on
 * its colonies. Built on vanilla's raid machinery - the same organize /
 * assemble / travel stages a punitive expedition uses, so the fleets are real
 * task forces from the faction's own military markets that can be met,
 * joined or intercepted on the way - with a final stage that goes for the
 * station instead of a colony.
 *
 * Planned and sized by PatronageBaseManager.considerBaseStrike; this class
 * only carries the operation out and reports on it.
 */
public class BaseStrikeIntel extends RaidIntel implements RaidDelegate {

	public static enum StrikeOutcome {
		BASE_DESTROYED,
		REPELLED,
		CALLED_OFF,
	}

	protected PirateBaseIntel base;
	protected MarketAPI from;
	protected FactionAPI pirates;
	protected String baseName;
	protected String preyedOnName;
	/** The system whose raid this strike answers; null for a strike on a base merely preying nearby. */
	protected String retaliationFor;
	protected BaseStrikeActionStage action;
	protected StrikeOutcome outcome;

	public BaseStrikeIntel(FactionAPI faction, List<MarketAPI> sources, PirateBaseIntel base,
			float strikeFP, String retaliationFor) {
		super(base.getSystem(), faction, null);
		this.delegate = this;
		this.retaliationFor = retaliationFor;
		this.base = base;
		this.from = sources.get(0);
		this.pirates = base.getMarket().getFaction();
		this.baseName = base.getMarket().getName();
		StarSystemAPI preyedOn = base.getTarget();
		if (preyedOn != null) preyedOnName = preyedOn.getNameWithLowercaseTypeShort();

		SectorEntityToken gather = from.getPrimaryEntity();
		SectorEntityToken jump = RouteLocationCalculator.findJumpPointToUse(faction, base.getEntity());
		if (gather == null || jump == null) {
			outcome = StrikeOutcome.CALLED_OFF;
			endImmediately();
			return;
		}

		// no organize stage: this isn't an attack on the player, so there is
		// no weeks-long public build-up - the task forces muster from their
		// markets the day the strike is ordered, sized to the base as it is
		// that day, and sail

		float abortMult = 0.5f;
		PEAssembleStage assemble = new PEAssembleStage(this, gather);
		for (MarketAPI source : sources) {
			assemble.addSource(source);
		}
		assemble.setSpawnFP(strikeFP);
		assemble.setAbortFP(strikeFP * abortMult);
		addStage(assemble);

		PETravelStage travel = new PETravelStage(this, gather, jump, false);
		travel.setAbortFP(strikeFP * abortMult);
		addStage(travel);

		action = new BaseStrikeActionStage(this, base);
		action.setAbortFP(strikeFP * abortMult);
		addStage(action);

		addStage(new PEReturnStage(this));

		Global.getSector().getIntelManager().addIntel(this, false);
	}

	/**
	 * Always tell the player: the launch (with its ETA), and how it ended,
	 * wherever they are. Vanilla only reports raids within comm relay range,
	 * which is how a strike could vanish from the intel screen unexplained.
	 */
	@Override
	public boolean shouldSendUpdate() {
		return true;
	}

	/**
	 * What stands between a strike force and the station, in the same units
	 * vanilla's raid autoresolve uses: every pirate fleet in the system (the
	 * garrison and the base's patrols among them) plus the station itself.
	 * Used both to size a strike when it is planned and to resolve it when it
	 * arrives, so the two can never disagree about what "enough" means.
	 */
	public static float defenseStrength(PirateBaseIntel base) {
		StarSystemAPI system = base.getSystem();
		FactionAPI pirates = base.getMarket().getFaction();
		return WarSimScript.getFactionStrength(pirates, system)
				+ stationStrength(base);
	}

	/** The station's share of defenseStrength. */
	public static float stationStrength(PirateBaseIntel base) {
		return WarSimScript.getStationStrength(base.getMarket().getFaction(), base.getSystem(),
				base.getEntity());
	}

	public PirateBaseIntel getBase() {
		return base;
	}

	public boolean isBaseGone() {
		return base.isEnding() || base.isEnded();
	}

	public StrikeOutcome getOutcome() {
		return outcome;
	}

	public void setOutcome(StrikeOutcome outcome) {
		this.outcome = outcome;
	}

	@Override
	protected void advanceImpl(float amount) {
		super.advanceImpl(amount);
		if (isEnding() || failStage >= 0 || outcome != null || action == null) return;
		if (currentStage >= getStageIndex(action)) return; // the action stage handles itself

		// nothing left to strike, or no longer at war with the pirates: the
		// operation is cancelled and whatever has already sailed goes home
		if (isBaseGone() || !faction.isHostileTo(pirates)) {
			outcome = StrikeOutcome.CALLED_OFF;
			if (currentStage < stages.size() && stages.get(currentStage) instanceof BaseRaidStage) {
				BaseRaidStage stage = (BaseRaidStage) stages.get(currentStage);
				stage.giveReturnOrdersToStragglers(stage.getRoutes());
			}
			forceFail(true);
		}
	}

	public void notifyRaidEnded(RaidIntel raid, RaidStageStatus status) {
		if (outcome == null) {
			if (failStage == 0) {
				outcome = StrikeOutcome.CALLED_OFF; // disrupted in planning
			} else if (failStage > 0) {
				outcome = StrikeOutcome.REPELLED;
			} else {
				outcome = isBaseGone() ? StrikeOutcome.BASE_DESTROYED : StrikeOutcome.REPELLED;
			}
		}
		if (outcome == StrikeOutcome.REPELLED && PiratePatConfig.enabled()) {
			PiratePatData.addLedger(Misc.ucFirst(faction.getDisplayName())
					+ " strike on the base in the " + system.getNameWithLowercaseTypeShort()
					+ " is beaten off", 0f);
		}
	}

	/**
	 * Standard task forces, but without the raider flag: these fleets are
	 * here for the station, and must not wander off to raid whatever colony
	 * happens to be in range.
	 */
	@Override
	public CampaignFleetAPI createFleet(String factionId, RouteData route, MarketAPI market,
			Vector2f locInHyper, Random random) {
		CampaignFleetAPI fleet = super.createFleet(factionId, route, market, locInHyper, random);
		if (fleet != null) {
			fleet.getMemoryWithoutUpdate().unset(MemFlags.MEMORY_KEY_RAIDER);
		}
		return fleet;
	}

	@Override
	public String getName() {
		String name = Misc.ucFirst(faction.getPersonNamePrefix()) + " Strike";
		if (outcome == StrikeOutcome.BASE_DESTROYED) return name + " - Base Destroyed";
		if (outcome == StrikeOutcome.REPELLED) return name + " - Repelled";
		if (outcome == StrikeOutcome.CALLED_OFF) return name + " - Called Off";
		return name;
	}

	@Override
	public String getSortString() {
		return "Strike";
	}

	@Override
	protected void addBulletPoints(TooltipMakerAPI info, ListInfoMode mode) {
		Color h = Misc.getHighlightColor();
		float initPad = 3f;
		if (mode == ListInfoMode.IN_DESC) initPad = 10f;
		Color tc = getBulletColorForMode(mode);

		bullet(info);

		info.addPara("Faction: " + faction.getDisplayName(), initPad, tc,
				faction.getBaseUIColor(), faction.getDisplayName());
		info.addPara("Target: %s, " + system.getNameWithLowercaseTypeShort(), 0f, tc,
				pirates.getBaseUIColor(), "pirate base");
		if (retaliationFor != null && mode != ListInfoMode.IN_DESC) {
			info.addPara("Retaliation for the raid on the " + retaliationFor, tc, 0f);
		}

		if (outcome == StrikeOutcome.BASE_DESTROYED) {
			info.addPara("Pirate base destroyed", tc, 0f);
		} else if (outcome == StrikeOutcome.REPELLED) {
			info.addPara("Strike force defeated", tc, 0f);
		} else if (outcome == StrikeOutcome.CALLED_OFF) {
			info.addPara("Strike called off", tc, 0f);
		} else {
			float eta = getETA();
			if (eta > 1 && failStage < 0) {
				info.addPara("Estimated %s " + getDaysString(eta) + " until arrival",
						0f, tc, h, "" + (int) Math.round(eta));
			} else if (action != null && action.getElapsed() > 0) {
				info.addPara("Currently in-system", tc, 0f);
			}
		}

		unindent(info);
	}

	@Override
	public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
		Color h = Misc.getHighlightColor();
		float opad = 10f;

		info.addImage(faction.getLogo(), width, 128, opad);

		String is = faction.getDisplayNameIsOrAre();
		String strDesc = getRaidStrDesc();
		int numFleets = (int) getOrigNumFleets();
		String fleets = "fleets";
		if (numFleets == 1) fleets = "large fleet, or several smaller ones";

		String why = "";
		if (retaliationFor != null) {
			why = ", in retaliation for its raid on the " + retaliationFor;
		} else if (preyedOnName != null) {
			why = ", which has been preying on shipping and colonies in the " + preyedOnName;
		}

		LabelAPI label = info.addPara(Misc.ucFirst(faction.getDisplayNameWithArticle()) + " " + is
				+ " mounting a strike against " + baseName + ", a pirate base in the "
				+ system.getNameWithLowercaseType() + why + ". The strike force is projected to be "
				+ strDesc + " and likely comprised of " + numFleets + " " + fleets + ".",
				opad, faction.getBaseUIColor(), faction.getDisplayNameWithArticleWithoutArticle());
		label.setHighlight(faction.getDisplayNameWithArticleWithoutArticle(), strDesc, "" + numFleets);
		label.setHighlightColors(faction.getBaseUIColor(), h, h);

		if (!isEnding() && !isBaseGone()) {
			float strikeStr = getRaidStr();
			float defense = defenseStrength(base);
			if (strikeStr < defense * 0.75f) {
				info.addPara("The strike force should be outmatched by the base and its defenders. "
						+ "In the absence of other factors, the strike is unlikely to succeed.", opad);
			} else if (strikeStr < defense * 1.25f) {
				info.addPara("The strike force is evenly matched with the base and its defenders.", opad);
			} else {
				info.addPara("The strike force is superior to the base and its defenders. "
						+ "Unless something changes, the base will be destroyed.", opad);
			}
		}

		info.addSectionHeading("Status",
				faction.getBaseUIColor(), faction.getDarkUIColor(), Alignment.MID, opad);

		for (RaidStage stage : stages) {
			boolean last = getStageIndex(stage) == failStage;
			// a strike cancelled mid-stage (base already gone, peace made)
			// leaves that stage still reading "currently assembling..."
			if (last && outcome == StrikeOutcome.CALLED_OFF
					&& stage.getStatus() != RaidStageStatus.FAILURE) {
				info.addPara("The strike has been called off.", opad);
			} else {
				stage.showStageInfo(info);
			}
			if (last) break;
		}
	}
}
