package org.scy.campaign.econ.industries;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.CommoditySpecAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.econ.impl.BaseIndustry;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.LuddicPathBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.Pair;
import org.apache.log4j.Logger;
import org.scy.campaign.econ.SCY_items;

import java.awt.*;

import static org.scy.SCY_txt.txt;

public class SCY_incom extends BaseIndustry {

  @Override
  public void apply() {
    super.apply(true);

    int size = market.getSize();

    demand(Commodities.CREW, size + 1);
    demand(Commodities.SUPPLIES, size);
    demand(Commodities.MARINES, size - 1);
    demand(Commodities.HEAVY_MACHINERY, size - 2);
    demand(Commodities.FUEL, size - 3);
    demand(Commodities.SHIPS, size - 4);
    demand(Commodities.LUXURY_GOODS, size - 5);
    demand(Commodities.DRUGS, size - 6);
    demand(Commodities.ORGANS, size - 7);
    demand(Commodities.HAND_WEAPONS, size - 8);

    Pair<String, Integer> deficit =
        getMaxDeficit(
            Commodities.CREW,
            Commodities.SUPPLIES,
            Commodities.MARINES,
            Commodities.HEAVY_MACHINERY,
            Commodities.FUEL,
            Commodities.SHIPS,
            Commodities.LUXURY_GOODS,
            Commodities.DRUGS,
            Commodities.ORGANS,
            Commodities.HAND_WEAPONS);

    supply(SCY_items.INTEL, Math.max(0, size - 4));

    applyDeficitToProduction(1, deficit, SCY_items.INTEL);

    if (!isFunctional()) {
      supply.clear();
    }
  }

  private final IntervalUtil tracker = new IntervalUtil(30, 90);
  // DEBUG
  //    private Integer maxDelay=3, minDelay=1;
  static Logger log = Global.getLogger(SCY_incom.class);
  private boolean bestFriends = false, aiCore = false;

  @Override
  public void advance(float amount) {
    super.advance(amount);

    // Allow the industry when well connected
    if (!bestFriends) {
      if (Global.getSector()
          .getPlayerFaction()
          .getRelationshipLevel("SCY")
          .isAtWorst(RepLevel.WELCOMING)) {
        Global.getSector().getPlayerFaction().addKnownIndustry(getId());
        log.info("Intelligence Command: added to player");
        bestFriends = true;
      }
    }

    // skip the rest if not a player market
    if (!market.isPlayerOwned()) {
      return;
    }

    if (Global.getSector().getEconomy().isSimMode()) return;
    if (!isFunctional()) return;

    float days = Global.getSector().getClock().convertToDays(amount);
    tracker.advance(days);

    // alpha core removed or downgraded
    float minDelay = 30f;
    float maxDelay = 90f;
    boolean hasAlphaCore = Commodities.ALPHA_CORE.equals(aiCoreId);
    if (aiCore && !hasAlphaCore) {
      log.info("Max reveal delay set to " + maxDelay + " for " + market.getName());
      tracker.setInterval(minDelay, maxDelay);
      aiCore = false;
    } else if (!aiCore && hasAlphaCore) {
      // ALPHA ai core installed
      log.info("Max reveal delay set to " + (2f * maxDelay / 3f) + " for " + market.getName());
      tracker.setInterval(minDelay, 2f * maxDelay / 3f);
      aiCore = true;
    }

    if (tracker.intervalElapsed()) {
      if (!getAllDeficit().isEmpty()) {
        return;
      }
      boolean revealed = false;

      // reveal threats
      MarketAPI intel_market = market;

      for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
        if (i instanceof LuddicPathBaseIntel && ((LuddicPathBaseIntel) i).isHidden()) {
          ((LuddicPathBaseIntel) i).makeKnown();
          log.info("Revealing: " + ((LuddicPathBaseIntel) i).getName());
          intel_market = ((LuddicPathBaseIntel) i).getMarket();
          revealed = true;
          break;
        }
        if (i instanceof PirateBaseIntel && ((PirateBaseIntel) i).isHidden()) {
          ((PirateBaseIntel) i).makeKnown();
          log.info("Revealing: " + ((PirateBaseIntel) i).getName());
          intel_market = ((PirateBaseIntel) i).getMarket();
          revealed = true;
          break;
        }
      }

      if (revealed && market.isPlayerOwned() && intel_market != null && intel_market.getStarSystem() != null) {
        MessageIntel intel =
            new MessageIntel(
                getCurrentName() + txt("indus_intel_0") + market.getName(),
                Misc.getBasePlayerColor());
        intel.addLine(
            BaseIntelPlugin.BULLET
                + txt("indus_intel_1")
                + " "
                + intel_market.getStarSystem().getName());
        intel.setIcon(Global.getSector().getPlayerFaction().getCrest());
        intel.setSound(BaseIntelPlugin.getSoundStandardUpdate());
        Global.getSector()
            .getCampaignUI()
            .addMessage(intel, CommMessageAPI.MessageClickAction.INTEL_TAB, market);
      }
    }
  }

  @Override
  public void unapply() {
    super.unapply();
  }

  @Override
  public boolean isAvailableToBuild() {
    if (!Global.getSector().getPlayerFaction().knowsIndustry(getId())) {
      return false;
    }
    return market.getPlanetEntity() != null;
  }

  @Override
  public boolean showWhenUnavailable() {
    return Global.getSector().getPlayerFaction().knowsIndustry(getId());
  }

  @Override
  protected void addAlphaCoreDescription(TooltipMakerAPI tooltip, AICoreDescriptionMode mode) {
    float opad = 10f;
    Color highlight = Misc.getHighlightColor();

    String pre = txt("indus_intel_2");
    if (mode == AICoreDescriptionMode.MANAGE_CORE_DIALOG_LIST
        || mode == AICoreDescriptionMode.INDUSTRY_TOOLTIP) {
      pre = txt("indus_intel_3");
    }

    if (mode == AICoreDescriptionMode.INDUSTRY_TOOLTIP) {
      CommoditySpecAPI coreSpec = Global.getSettings().getCommoditySpec(aiCoreId);
      TooltipMakerAPI text = tooltip.beginImageWithText(coreSpec.getIconName(), 48);
      text.addPara(pre + txt("indus_intel_4"), 0f, highlight, txt("indus_intel_5"));
      tooltip.addImageWithText(opad);
      return;
    }

    tooltip.addPara(pre + txt("indus_intel_4"), 0f, highlight, txt("indus_intel_5"));
  }
}
