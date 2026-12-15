/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package org.scy.world;

import com.fs.starfarer.api.campaign.*;
import org.lazywizard.lazylib.MathUtils;

import static org.scy.SCY_txt.txt;

/**
 * @author Tartiflette
 */
public class SCY_outposts implements SectorGeneratorPlugin {
  @Override
  public void generate(SectorAPI sector) {
    StarSystemAPI system = sector.getStarSystem("tyle");
    if (system != null) {
      PlanetAPI planet = null;
      for (PlanetAPI p : system.getPlanets()) {
        if ("antillia_b".equals(p.getId())) {
          planet = p;
          break;
        }
      }
      SectorEntityToken focus = planet != null ? planet : system.getStar();
      if (focus != null) {
        SectorEntityToken outpostA =
            system.addCustomEntity("SCY_tyleOutpost", txt("stm_tyle"), "SCY_outpost", "SCY");
        outpostA.setCircularOrbitPointingDown(
            focus, MathUtils.getRandomNumberInRange(0, 360), planet != null ? 500 : 4000, 60);
      }
    }

    system = sector.getStarSystem("askonia");
    if (system != null && system.getStar() != null) {
      SectorEntityToken outpostB =
          system.addCustomEntity("SCY_askoniaOutpost", txt("stm_askonia"), "SCY_outpost", "SCY");
      outpostB.setCircularOrbitPointingDown(system.getStar(), 230, 11000, 600);
    }
  }
}
