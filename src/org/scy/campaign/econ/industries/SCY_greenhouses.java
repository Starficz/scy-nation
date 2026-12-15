package org.scy.campaign.econ.industries;

import com.fs.starfarer.api.impl.campaign.econ.impl.BaseIndustry;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.util.Pair;

public class SCY_greenhouses extends BaseIndustry {

  @Override
  public void apply() {
    super.apply(true);

    int size = market.getSize();

    demand(Commodities.CREW, size - 1);
    demand(Commodities.HEAVY_MACHINERY, size - 2);
    demand(Commodities.VOLATILES, size - 3);

    Pair<String, Integer> deficit =
        getMaxDeficit(Commodities.HEAVY_MACHINERY, Commodities.CREW, Commodities.VOLATILES);

    supply(Commodities.FOOD, Math.max(0, size - 2));
    supply(Commodities.ORGANICS, Math.max(0, size - 3));

    applyDeficitToProduction(1, deficit, Commodities.FOOD, Commodities.ORGANICS);

    if (!isFunctional()) {
      supply.clear();
    }
  }

  @Override
  public void unapply() {
    super.unapply();
  }

  @Override
  public boolean canImproveToIncreaseProduction() {
    return true;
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
