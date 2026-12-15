package org.scy.campaign.econ.industries;

import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.econ.impl.BaseIndustry;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.util.Misc;

public class SCY_shipDealer extends BaseIndustry {

  private static final String SUBMARKET_ID = "SCY_amityDealer";
  protected transient SubmarketAPI saved = null;

  @Override
  public void apply() {
    super.apply(true);

    int size = market.getSize();

    demand(Commodities.CREW, size - 1);
    demand(Commodities.SUPPLIES, size - 1);
    demand(Commodities.FUEL, size - 1);
    demand(Commodities.SHIPS, size - 3);

    if (isFunctional()) {
      if (market.getSubmarket(SUBMARKET_ID) == null) {
        if (saved != null) {
          market.addSubmarket(saved);
        } else {
          market.addSubmarket(SUBMARKET_ID);
        }
      }
    } else {
      supply.clear();
      SubmarketAPI existing = market.getSubmarket(SUBMARKET_ID);
      if (existing != null) {
        saved = existing;
        market.removeSubmarket(SUBMARKET_ID);
      }
    }

    // Military Market
    boolean militaryBase = getSpec().hasTag(Industries.TAG_MILITARY);
    boolean command = getSpec().hasTag(Industries.TAG_COMMAND);
    MemoryAPI memory = market.getMemoryWithoutUpdate();
    if (militaryBase || command) {
      Misc.setFlagWithReason(memory, MemFlags.MARKET_MILITARY, getModId(), true, -1);
    }
  }

  @Override
  public void unapply() {
    super.unapply();
    SubmarketAPI existing = market.getSubmarket(SUBMARKET_ID);
    if (existing != null) {
      saved = existing;
      market.removeSubmarket(SUBMARKET_ID);
    }
  }

  @Override
  public boolean isAvailableToBuild() {
    return false;
  }

  @Override
  public boolean showWhenUnavailable() {
    return false;
  }
}
