package information.enemy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import bwapi.Game;
import bwapi.Position;
import bwapi.Race;
import bwapi.Unit;
import bwapi.UnitType;
import information.GameState;
import information.MapInfo;
import information.enemy.enemyopeners.EnemyStrategy;
import information.enemy.enemytechbuildings.EnemyTechBuilding;
import information.enemy.enemytechunits.EnemyTechUnits;
import macro.buildorders.BuildOrder;
import macro.buildorders.BuildType;
import macro.buildpivots.BuildPivot;
import macro.buildpivots.BuildPivotName;
import map.bwemwrappers.Base;
import util.Time;

public class EnemyInformation {
    private HashSet<EnemyUnits> enemyUnits;
    private HashSet<EnemyUnits> validThreats;
    private HashSet<EnemyUnits> enemiesInBase = new HashSet<>();
    private HashSet<Integer> completedSunkenIDs = new HashSet<>();
    private HashSet<EnemyTechUnits> enemyTechUnits;
    private HashSet<EnemyTechBuilding> enemyTechBuildings;
    private HashSet<UnitType> techunitResponse;
    private MapInfo mapInfo;
    private Game game;
    private GameState gameState;
    private EnemyUnits startingEnemyBase;
    private EnemyStrategyManager enemyStrategyManager;
    private EnemyUpgrades enemyUpgrades;
    private EnemyStrategy enemyOpener;
    private int openerDefenseTimer = 0;
    private int openerDetectedFrame = 0;
    private float enemyArmySupply = 0;
    private float enemySupplyLost = 0;
    private static final int OPENER_DEFENSE_TIME = 4320;

    public EnemyInformation(MapInfo mapInfo, Game game, GameState gameState) {
        this.mapInfo = mapInfo;
        this.game = game;
        this.gameState = gameState;

        enemyUnits = gameState.getKnownEnemyUnits();
        validThreats = gameState.getKnownValidThreats();
        enemyTechUnits = gameState.getKnownEnemyTechUnits();
        enemyTechBuildings = gameState.getKnownEnemyTechBuildings();
        techunitResponse = gameState.getTechUnitResponse();
        startingEnemyBase = gameState.getStartingEnemyBase();

        enemyStrategyManager = new EnemyStrategyManager(mapInfo, game);
        enemyUpgrades = new EnemyUpgrades(game);
    }

    private boolean previouslyDiscovered(Unit unit) {
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyID() == unit.getID()) {
                return true;
            }
        }
        return false;
    }

    private boolean checkForBuildings() {
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyType().isBuilding()) {
                return true;
            }
        }
        return false;
    }

    private Base setEnemyNatural() {
        if (mapInfo.getEnemyMain() == null) {
            return null;
        }

        Base enemyMain = mapInfo.getEnemyMain();
        Base closestBase = null;

        int shortestPathLength = Integer.MAX_VALUE;

        for (Base base : mapInfo.getMapBases()) {
            if (base.equals(enemyMain)) {
                continue;
            }

            if (base.getGeysers().isEmpty()) {
                continue;
            }

            List<Position> path = mapInfo.getPathFinding().findPath(
                    enemyMain.getLocation().toPosition(),
                    base.getLocation().toPosition()
            );

            if (path != null && !path.isEmpty() && path.size() < shortestPathLength) {
                shortestPathLength = path.size();
                closestBase = base;
            }
        }

        return closestBase;
    }

    private void enemyInBase() {
        boolean inBase = false;
        boolean flyerInBase = false;
        enemiesInBase.clear();

        for (EnemyUnits enemyUnit : enemyUnits) {
            if (!enemyUnit.getEnemyType().canAttack()
                    && !enemyUnit.getEnemyType().isBuilding()
                    && enemyUnit.getEnemyType() != UnitType.Protoss_Shuttle
                    && enemyUnit.getEnemyType() != UnitType.Terran_Dropship) {
                continue;
            }

            if (enemyUnit.getEnemyType().isBuilding() && enemyUnit.getEnemyUnit().isLifted()) {
                continue;
            }

            Position enemyPos = enemyUnit.getEnemyUnit().getPosition();

            if (enemyUnit.getEnemyType().isFlyer() && !enemyUnit.getEnemyType().isBuilding()
                    && mapInfo.isFlyerInOwnedBase(enemyPos)) {
                inBase = true;
                flyerInBase = true;
                enemiesInBase.add(enemyUnit);
                continue;
            }

            if (mapInfo.getBaseTiles().contains(enemyUnit.getEnemyUnit().getTilePosition())) {
                inBase = true;
                enemiesInBase.add(enemyUnit);
            }
            else if (mapInfo.getMinBaseTiles().contains(enemyUnit.getEnemyUnit().getTilePosition())) {
                inBase = true;
                enemiesInBase.add(enemyUnit);
            }
            else if (mapInfo.getNaturalTiles().contains(enemyUnit.getEnemyUnit().getTilePosition()) && enemyUnit.getEnemyType().isBuilding()) {
                inBase = true;
                enemiesInBase.add(enemyUnit);
            }
            else if (mapInfo.getNaturalTiles().contains(enemyUnit.getEnemyUnit().getTilePosition()) && (mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural())) {
                if (enemyUnit.getEnemyType().isWorker()) {
                    continue;
                }

                inBase = true;
                enemiesInBase.add(enemyUnit);
            }
        }

        gameState.setEnemyInBase(inBase);
        gameState.setEnemyFlyerInBase(flyerInBase);
    }

    private void enemyInNatural() {
        if (mapInfo.getNaturalBase() == null) {
            return;
        }

        for (EnemyUnits enemyUnit : enemyUnits) {
            int workerCount = 0;

            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (!enemyUnit.getEnemyType().canAttack() && !enemyUnit.getEnemyType().isBuilding()) {
                continue;
            }

            if (enemyUnit.getEnemyType().isWorker() && mapInfo.getNaturalTiles().contains(enemyUnit.getEnemyTilePosition())) {
                workerCount++;

                if (workerCount >= 3) {
                    gameState.setEnemyInNatural(true);
                    return;
                }
                continue;
            }

            Position enemyPos = enemyUnit.getEnemyUnit().getPosition();

            if (mapInfo.getNaturalTiles().contains(enemyUnit.getEnemyTilePosition())) {
                gameState.setEnemyInNatural(true);
                return;
            }
            else if (enemyUnit.getEnemyType().isFlyer()) {
                if (enemyPos.getDistance(mapInfo.getNaturalBase().getCenter()) < 400 && mapInfo.isNaturalOwned()) {
                    gameState.setEnemyInNatural(true);
                    return;
                }
            }
        }
        gameState.setEnemyInNatural(false);
    }

    public boolean hasType(UnitType unitType) {
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyType() == unitType) {
                return true;
            }
        }
        return false;
    }

    public int staticDefenseCount() {
        int count = 0;
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyType() == UnitType.Zerg_Sunken_Colony
                    || enemyUnit.getEnemyType() == UnitType.Protoss_Photon_Cannon) {
                count++;
            }
        }
        return count;
    }

    public boolean outRangingUnitNearby(EnemyUnits enemyUnit, UnitType friendlyUnitType, int range) {
        if (enemyUnit.getEnemyPosition() == null) {
            return false;
        }
        
        for (EnemyUnits outRangingUnit : enemyUnits) {
            if (outRangingUnit.getEnemyID() == enemyUnit.getEnemyID() || outRangingUnit.getEnemyPosition() == null) {
                continue;
            }

            if (!outRangingUnit.getEnemyType().canAttack() || outRangingUnit.getEnemyType().isBuilding() || outRangingUnit.getEnemyType() == UnitType.Terran_Marine) {
                continue;
            }

            if (outRangingUnit.getEnemyType().groundWeapon().maxRange() + 32 >= friendlyUnitType.groundWeapon().maxRange()) {
                if (outRangingUnit.getEnemyPosition().getDistance(enemyUnit.getEnemyPosition()) <= range) {
                    return true;
                }
            }
        }
        return false;
    }

    private void checkTechUnits() {
        BuildType buildType = gameState.getStartingOpener().buildType();
        if (gameState.hasPivoted()) {
            buildType = gameState.getSelectedPivot().buildType();
        }

        techunitResponse.clear();
        for (EnemyTechUnits enemyTechUnit : enemyStrategyManager.getEnemyTechUnits()) {
            boolean detected = enemyTechUnit.isEnemyTechUnit(enemyUnits);
            boolean researchTriggered = enemyTechUnit.isResearchTriggered(enemyUnits);
            if ((detected || researchTriggered) && !enemyTechUnits.contains(enemyTechUnit)) {
                if (!enemyTechUnit.hasTriggeredResponse()) {
                    enemyTechUnit.techBuildingResponse();
                    enemyTechUnit.techUpgradeResponse();
                    enemyTechUnit.setTriggeredResponse(true);
                    enemyTechUnit.setFirstDetectedFrame(game.getFrameCount());
                }

                enemyTechUnits.add(enemyTechUnit);
            }
            else if (!detected && !researchTriggered && enemyTechUnits.contains(enemyTechUnit)) {
                enemyTechUnits.remove(enemyTechUnit);
            }

            if (detected) {
                techunitResponse.addAll(enemyTechUnit.getResponseUnitTypes(buildType));
            }
        }
    }

    private void checkTechBuildings() {
        for (EnemyTechBuilding enemyBuilding : enemyStrategyManager.getEnemyBuildings()) {
            if (!enemyBuilding.hasTriggeredResponse() && enemyBuilding.isEnemyBuilding(enemyUnits)) {
                enemyBuilding.friendlyBuildingResponse();
                enemyBuilding.friendlyUpgradeResponse();
                enemyBuilding.setTriggeredResponse(true);
                enemyTechBuildings.add(enemyBuilding);
            }
        }
    }

    private boolean isThreat(Unit unit) {
        return unit.getType() == UnitType.Zerg_Lurker ||
                unit.getType() == UnitType.Zerg_Sunken_Colony && !unit.isMorphing() ||
                unit.getType() == UnitType.Protoss_Photon_Cannon && unit.isPowered() ||
                unit.getType() == UnitType.Terran_Bunker;
    }

    //TODO: add time limit in enemy strategy to change check times depending on strategy
    private void checkOpenerDefense(Time currentTime) {
        if (enemyOpener != null && !enemyOpener.isStrategyDefended()) {
            openerDefenseTimer++;

            switch (enemyOpener.getStrategyName()) {
                case DTRUSH:
                    if (currentTime.greaterThan(new Time(6,0))) {
                        enemyOpener.setDefendedStrategy(true);
                        return;
                    }
                    break;
                case TWOFACTANK:
                    if (currentTime.greaterThan(new Time(6,0))) {
                        enemyOpener.setDefendedStrategy(true);
                        return;
                    }
                    break;
                case SHUTTLERUSH:
                    if (currentTime.greaterThan(new Time(6,30))) {
                        enemyOpener.setDefendedStrategy(true);
                        return;
                    }
                    break;
                default:
                    if (!gameState.isEnemyInBase() && currentTime.greaterThan(new Time(5,0))) {
                        enemyOpener.setDefendedStrategy(true);
                        return;
                    }
                    break;
            }
        }
    }

    private void endTimedPivotRush(Time currentTime) {
        BuildPivot selectedPivot = gameState.getSelectedPivot();
        if (selectedPivot == null || !selectedPivot.isRushActive()) {
            return;
        }

        if (selectedPivot.getBuildPivotName() == BuildPivotName.MECHBUNKERRUSH && currentTime.greaterThan(new Time(5, 0))) {
            selectedPivot.setRushActive(false);
        }
    }

    public boolean beingSieged() {
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyType() == UnitType.Terran_Siege_Tank_Siege_Mode) {
                if (mapInfo.hasBunkerInNatural()) {
                    if (enemyUnit.getEnemyUnit().getDistance(gameState.getBunkerPosition().toPosition()) < 450) {
                        return true;
                    }
                }
                else {
                    if (enemyUnit.getEnemyUnit().getDistance(gameState.getBunkerPosition().toPosition()) < 800) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void updateGuardedBases() {
        if (gameState.getEnemyRace() != Race.Zerg || gameState.getCurrentBuildType() != BuildType.BIO) {
            gameState.setEnemyBasesGuarded(false);
            return;
        }

        BuildPivot selectedPivot = gameState.getSelectedPivot();
        if (selectedPivot != null && selectedPivot.ignoresGuardedBases(new Time(game.getFrameCount()))) {
            gameState.setEnemyBasesGuarded(false);
            return;
        }

        HashMap<UnitType, Integer> unitTypeCount = gameState.getUnitTypeCount();
        int tankCount = unitTypeCount.getOrDefault(UnitType.Terran_Siege_Tank_Tank_Mode, 0)
                + unitTypeCount.getOrDefault(UnitType.Terran_Siege_Tank_Siege_Mode, 0);

        if (tankCount > 0) {
            gameState.setEnemyBasesGuarded(false);
            return;
        }

        int bioSupply = unitTypeCount.getOrDefault(UnitType.Terran_Marine, 0)
                + unitTypeCount.getOrDefault(UnitType.Terran_Firebat, 0)
                + unitTypeCount.getOrDefault(UnitType.Terran_Medic, 0);
        int allowedSunkens = bioSupply / 10;
        Base enemyMain = mapInfo.getEnemyMain();
        Base enemyNatural = mapInfo.getEnemyNatural();
        int mainSunkens = 0;
        int naturalSunkens = 0;

        for (EnemyUnits sunken : enemyUnits) {
            if (sunken.getEnemyType() != UnitType.Zerg_Sunken_Colony || sunken.getEnemyPosition() == null) {
                continue;
            }

            if (sunken.getEnemyUnit() != null && sunken.getEnemyUnit().isVisible() && sunken.getEnemyUnit().isCompleted()) {
                completedSunkenIDs.add(sunken.getEnemyID());
            }

            if (!completedSunkenIDs.contains(sunken.getEnemyID())) {
                continue;
            }

            double mainDistance = Double.MAX_VALUE;
            double naturalDistance = Double.MAX_VALUE;

            if (enemyMain != null) {
                mainDistance = sunken.getEnemyPosition().getDistance(enemyMain.getCenter());
            }

            if (enemyNatural != null) {
                naturalDistance = sunken.getEnemyPosition().getDistance(enemyNatural.getCenter());
            }

            if (mainDistance < 500 && mainDistance <= naturalDistance) {
                mainSunkens++;
            }
            else if (naturalDistance < 500) {
                naturalSunkens++;
            }
        }

        gameState.setEnemyBasesGuarded(mainSunkens > allowedSunkens || naturalSunkens > allowedSunkens);
    }

    public int getEnemySupplyInRange(Unit bunker) {
        int supply = 0;
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (enemyUnit.getEnemyType() == UnitType.Zerg_Overlord) {
                continue;
            }

            if (enemyUnit.getEnemyType().isWorker()) {
                continue;
            }

            if (enemyUnit.getEnemyUnit().getType().isFlyer() || !enemyUnit.getEnemyUnit().isDetected()) {
                continue;
            }

            if (!enemyUnit.getEnemyUnit().exists()) {
                continue;
            }
            
            if (enemyUnit.getEnemyPosition().getApproxDistance(bunker.getPosition()) < 400) {
                supply += enemyUnit.getEnemyType().supplyRequired();
            }
        }
        return supply;
    }

    public int getNonWorkerEnemySupply() {
        int supply = 0;
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyType().isWorker() || enemyUnit.getEnemyType().isBuilding()) {
                continue;
            }
            supply += enemyUnit.getEnemyType().supplyRequired() / 2;
        }
        return supply;
    }

    public void onFrame() {
        Time currentTime = new Time(game.getFrameCount());
        enemyInBase();
        enemyInNatural();
        checkOpenerDefense(currentTime);
        endTimedPivotRush(currentTime);
        checkTechUnits();
        checkTechBuildings();
        enemyUpgrades.onFrame();
        gameState.setBeingSieged(beingSieged());
        updateGuardedBases();

        enemyArmySupply = 0;
        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyUnit.getEnemyUnit().isVisible()) {
                if (enemyUnit.getEnemyUnit().getType() != enemyUnit.getEnemyType()) {
                    updateUnitType(enemyUnit);
                }
                enemyUnit.setEnemyPosition(enemyUnit.getEnemyUnit().getPosition());
                enemyUnit.setEnemyTilePosition(enemyUnit.getEnemyUnit().getTilePosition());
                enemyUnit.setBurrowed(enemyUnit.getEnemyUnit().isBurrowed());
                enemyUnit.setStaleFrame(-1);
            }

            if (enemyUnit.getEnemyType() == UnitType.Spell_Scanner_Sweep) {
                enemyUnit.setSweepTimer();
            }

            //Remove irradiated units that die out of view
            if (enemyUnit.getEnemyUnit().isIrradiated()) {
                enemyUnit.setIrradiateTimer();
            }

            UnitType enemyType = enemyUnit.getEnemyType();
            if (!enemyType.isBuilding() && !enemyType.isWorker()) {
                enemyArmySupply += enemyType.supplyRequired() / 2.0f;
            }
        }
        enemyUnits.removeIf(eu -> eu.getEnemyType().isBuilding()
                && eu.getEnemyPosition() != null
                && !eu.getEnemyUnit().isVisible()
                && game.isVisible(eu.getEnemyPosition().toTilePosition()));

        if (!checkForBuildings()) {
            gameState.setEnemyBuildingDiscovered(false);
        }

        enemyUnits.removeIf(eu -> eu.getIrradiateTimer() > 240 || eu.getSweepTimer() > 224);
        validThreats.removeIf(eu -> eu.getIrradiateTimer() > 240 || !enemyUnits.contains(eu));

        if (gameState.isOpenerLocked()) {
            return;
        }

        if (enemyOpener != null && game.getFrameCount() - openerDetectedFrame > enemyOpener.getOpenerSwitchWindow().getFrames()) {
            gameState.setOpenerLocked(true);
            return;
        }

        for (EnemyStrategy enemyStrategy : enemyStrategyManager.getEnemyStrategies()) {
            if (!enemyStrategy.isHardLockedWhenSeen()) {
                continue;
            }

            if (!enemyStrategy.isEnemyStrategy(enemyUnits, currentTime)) {
                continue;
            }

            enemyOpener = enemyStrategy;
            gameState.setEnemyOpener(enemyOpener);
            gameState.setOpenerLocked(true);
            game.sendText("Enemy opener locked: " + enemyStrategy.getStrategyName());
            return;
        }

        if (enemyOpener != null && enemyOpener.isEnemyStrategy(enemyUnits, currentTime)) {
            return;
        }

        for (EnemyStrategy enemyStrategy : enemyStrategyManager.getEnemyStrategies()) {
            if (enemyStrategy.isPreviouslySeen()) {
                continue;
            }

            if (!enemyStrategy.isEnemyStrategy(enemyUnits, currentTime)) {
                continue;
            }

            boolean firstDetection = enemyOpener == null;
            enemyOpener = enemyStrategy;
            enemyStrategy.setPreviouslySeen(true);
            gameState.setEnemyOpener(enemyOpener);

            if (firstDetection) {
                openerDetectedFrame = game.getFrameCount();
                game.sendText("Potential enemy opener detected: " + enemyStrategy.getStrategyName());
            }
            else {
                openerDefenseTimer = 0;
                game.sendText("Switched enemy opener to: " + enemyStrategy.getStrategyName());
            }

            if (enemyStrategy.isHardLockedWhenSeen()) {
                gameState.setOpenerLocked(true);
            }
            return;
        }
    }

    public void onUnitDiscover(Unit unit) {
        if (unit.getPlayer() == game.neutral() && unit.getType() != UnitType.Spell_Scanner_Sweep) {
            return;
        }

        if (gameState.getEnemyRace() == Race.Unknown) {
            gameState.setEnemyRace(unit.getType().getRace());
        }

        if (!previouslyDiscovered(unit)) {
            addEnemyUnit(unit);

            if (unit.getType().isBuilding()) {
                gameState.setEnemyBuildingDiscovered(true);
            }
        }

        if (gameState.getStartingEnemyBase() == null) {
            if (unit.getType().isResourceDepot()) {
                for (EnemyUnits enemyUnit : enemyUnits) {
                    if (enemyUnit.getEnemyType().isResourceDepot() && enemyUnit.getEnemyID() == unit.getID()
                    && mapInfo.getStartingBases().stream().anyMatch(base -> base.getLocation().getDistance(unit.getTilePosition()) < 10)) {
                        gameState.setStartingEnemyBase(enemyUnit);
                        mapInfo.setEnemyMain(mapInfo.getStartingBases().stream().filter(base -> base.getLocation().getDistance(unit.getTilePosition()) < 10).findAny().orElse(null));
                        mapInfo.setEnemyNatural(setEnemyNatural());
                        break;
                    }
                }
            }
        }

        if (mapInfo.getEnemyMain() == null && mapInfo.getEnemyNatural() == null && unit.getType().isResourceDepot()) {
            boolean atStartingBase = mapInfo.getStartingBases().stream()
                    .anyMatch(base -> base.getLocation().getDistance(unit.getTilePosition()) < 10);

            if (!atStartingBase) {
                Position depotPosition = unit.getTilePosition().toPosition();

                Base seenBase = null;
                double closestBaseDistance = Double.MAX_VALUE;

                for (Base base : mapInfo.getMapBases()) {
                    double distance = base.getLocation().getDistance(unit.getTilePosition());
                    if (distance < closestBaseDistance) {
                        closestBaseDistance = distance;
                        seenBase = base;
                    }
                }

                Base inferredMain = null;
                int shortestStartingPath = Integer.MAX_VALUE;

                for (Base startingBase : mapInfo.getStartingBases()) {
                    List<Position> path = mapInfo.getPathFinding().findPath(startingBase.getLocation().toPosition(), depotPosition);
                    if (path != null && !path.isEmpty() && path.size() < shortestStartingPath) {
                        shortestStartingPath = path.size();
                        inferredMain = startingBase;
                    }
                }

                if (seenBase != null && inferredMain != null) {
                    mapInfo.setEnemyMain(inferredMain);
                    mapInfo.setEnemyNatural(seenBase);
                }
            }
        }

        if (isThreat(unit)) {
            for (EnemyUnits threat : validThreats) {
                if (threat.getEnemyID() == unit.getID()) {
                    return;
                }
            }

            for (EnemyUnits enemyUnit : enemyUnits) {
                if (enemyUnit.getEnemyID() == unit.getID()) {
                    validThreats.add(enemyUnit);
                    break;
                }
            }

        }

    }

    public void onUnitShow(Unit unit) {
        if (isThreat(unit)) {
            for (EnemyUnits threat : validThreats) {
                if (threat.getEnemyID() == unit.getID()) {
                    return;
                }
            }
            for (EnemyUnits enemyUnit : enemyUnits) {
                if (enemyUnit.getEnemyID() == unit.getID()) {
                    validThreats.add(enemyUnit);
                }
            }
        }
    }

    public void onUnitDestroy(Unit unit) {
        if (unit.getPlayer() == game.self() && !unit.getType().isWorker() && unit.getType().supplyRequired() > 0) {
            enemySupplyLost = 0;
        }

        for (EnemyUnits enemyUnit : enemyUnits) {
            if (enemyOpener != null && enemyOpener.getPriorityEnemyUnit() != null) {
                if (enemyOpener.getPriorityEnemyUnit().getEnemyID() == unit.getID()) {
                    enemyOpener.setPriorityEnemyUnit(null);
                }
            }

            if (enemyUnit.getEnemyID() == unit.getID()) {
                if (!enemyUnit.getEnemyType().isWorker()) {
                    enemySupplyLost += enemyUnit.getEnemyType().supplyRequired() / 2.0f;
                }
                enemyUnits.remove(enemyUnit);
                break;
            }
        }

        gameState.setEnemySupplyLost(enemySupplyLost);

        for (EnemyUnits threat : validThreats) {
            if (threat.getEnemyID() == unit.getID()) {
                validThreats.remove(threat);
                break;
            }
        }

        if (!checkForBuildings() && unit.getType().isBuilding()) {
            gameState.setEnemyBuildingDiscovered(false);
        }

        BuildPivot selectedPivot = gameState.getSelectedPivot();
        if (selectedPivot == null) {
            return;
        }

        if (selectedPivot.proxyBuildings().contains(UnitType.Terran_Bunker)
                && unit.getType().isResourceDepot() && unit.getPlayer() != game.self() && mapInfo.getEnemyNatural() != null
                && mapInfo.getEnemyNatural().getLocation().getDistance(unit.getTilePosition()) < 10) {
            selectedPivot.setNaturalDepotKilled(selectedPivot.getBuildPivotName() == BuildPivotName.MECHBUNKERRUSH);
            selectedPivot.setRushActive(false);
            return;
        }

        if (selectedPivot.isRushActive()) {
            if (selectedPivot.getBuildPivotName() == BuildPivotName.MECHBUNKERRUSH
                    && unit.getPlayer() == game.self()
                    && unit.getType() == UnitType.Terran_Bunker
                    && !mapInfo.getBaseTiles().contains(unit.getTilePosition())
                    && !mapInfo.getNaturalTiles().contains(unit.getTilePosition())) {
                selectedPivot.setRushActive(false);
                return;
            }
        }
    }

    public void onUnitRenegade(Unit unit) {
        if (unit.getPlayer() != game.self() && game.enemy() ==  unit.getPlayer() && !previouslyDiscovered(unit)) {
            if (unit.getType() == UnitType.Zerg_Extractor || unit.getType() == UnitType.Terran_Refinery || unit.getType() == UnitType.Protoss_Assimilator) {
                addEnemyUnit(unit);
            }
        }
    }

    private void updateUnitType(EnemyUnits enemyUnit) {
        enemyUnit.setEnemyType(enemyUnit.getEnemyUnit().getType());
    }



    private void addEnemyUnit(Unit unit) {
        enemyUnits.add(new EnemyUnits(unit.getID(), unit));
    }

    public HashSet<EnemyUnits> getEnemyUnits() {
        return enemyUnits;
    }

    public HashSet<EnemyUnits> getEnemiesInBase() {
        return enemiesInBase;
    }

    //Fix later
    public EnemyUnits getStartingEnemyBase() {
        return gameState.getStartingEnemyBase();
    }

    public MapInfo getBaseInfo() {
        return mapInfo;
    }

    public BuildOrder getStartingOpener() {
        return gameState.getStartingOpener();
    }

    public HashSet<EnemyTechUnits> getEnemyTechUnits() {
        return enemyTechUnits;
    }

    public HashSet<UnitType> getTechUnitResponse() {
        return techunitResponse;
    }

    public float getEnemyArmySupply() {
        return enemyArmySupply;
    }

    public EnemyUpgrades getEnemyUpgrades() {
        return enemyUpgrades;
    }
}
