package information.enemy.enemytechunits;

import bwapi.UnitType;
import information.enemy.EnemyUnits;

import java.util.Collections;
import java.util.HashSet;

public class Hydralisk extends EnemyTechUnits {
    public Hydralisk() {
        super("Hydralisk", false, Collections.emptyList());
    }

    public boolean isEnemyTechUnit(HashSet<EnemyUnits> enemyUnits) {
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyType() == null) {
                continue;
            }

            if (enemyUnit.getEnemyType() == UnitType.Zerg_Hydralisk) {
                return true;
            }
        }
        return false;
    }

    public void techBuildingResponse() {
        getFriendlyBuildingResponse().add(UnitType.Terran_Factory);
    }

    public void techUpgradeResponse() {
    }
}
