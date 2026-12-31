package information.enemy.enemytechbuildings.zerg;

import java.util.HashSet;

import bwapi.UnitType;
import information.enemy.EnemyUnits;
import information.enemy.enemytechbuildings.EnemyTechBuilding;

public class HydraliskDen extends EnemyTechBuilding {
    public HydraliskDen() {
        super("Hydralisk Den", UnitType.Zerg_Hydralisk_Den);
    }

    public boolean isEnemyBuilding(HashSet<EnemyUnits> enemyUnits) {
        return enemyUnits.stream().anyMatch(unit -> unit.getEnemyType() == buildingType);
    }

    public void friendlyBuildingResponse() {
        friendlyBuildingResponse.add(UnitType.Terran_Factory);
    }
}
