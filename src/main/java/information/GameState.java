package information;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.PriorityQueue;

import bwapi.Game;
import bwapi.Player;
import bwapi.Position;
import bwapi.Race;
import bwapi.TechType;
import bwapi.TilePosition;
import bwapi.Unit;
import bwapi.UnitType;
import config.Config;
import information.enemy.EnemyUnits;
import information.enemy.enemyarmycomposition.EnemyArmyCompManager;
import information.enemy.enemyopeners.EnemyStrategy;
import information.enemy.enemytechbuildings.EnemyTechBuilding;
import information.enemy.enemytechunits.EnemyTechUnits;
import macro.ResourceTracking;
import macro.buildorders.BuildOrder;
import macro.buildorders.BuildOrderManager;
import macro.buildorders.BuildType;
import macro.buildorders.BunkerLocation;
import macro.buildpivots.BuildPivot;
import macro.buildtransitions.BuildTransition;
import map.BuildTiles;
import planner.BuildComparator;
import planner.PlannedItem;
import planner.PlannedItemStatus;
import planner.PlannedItemType;
import unitgroups.units.CombatUnits;
import unitgroups.units.WorkerStatus;
import unitgroups.units.Workers;
import util.Time;

public class GameState {
    private Game game;
    private Config config;
    private MapInfo mapInfo;
    private Player player;
    private BuildTiles buildTiles;
    private ResourceTracking resourceTracking;
    private BuildOrderManager buildOrderManager;
    private EnemyStrategy enemyOpener = null;
    private boolean openerLocked = false;
    private BuildPivot selectedPivot = null;
    private Race enemyRace = Race.Unknown;

    private BuildOrder startingOpener = null;
    private EnemyUnits startingEnemyBase = null;
    private EnemyUnits enemyScout = null;
    private TilePosition bunkerPosition = null;
    private Time time = new Time(0);
    private float enemySupplyLost = 0;

    private boolean enemyInBase = false;
    private boolean enemyInNatural = false;
    private boolean enemyBuildingDiscovered = false;
    private boolean enemyFlyerInBase = false;
    private boolean canExpand = false;
    private boolean hasDepletingBase = false;
    private boolean hasPivoted = false;
    private boolean hasTransitioned = false;
    private boolean beingSieged = false;
    private boolean enemyBasesGuarded = false;

    private HashSet<CombatUnits> combatUnits = new HashSet<>();
    private HashSet<Unit> productionBuildings = new HashSet<>();
    private HashSet<Unit> allBuildings = new HashSet<>();
    private HashSet<Workers> workers = new HashSet<>();
    private HashSet<EnemyUnits> knownEnemyUnits = new HashSet<>();
    private HashSet<EnemyUnits> knownValidThreats = new HashSet<>();
    private HashSet<EnemyTechUnits> knownEnemyTechUnits = new HashSet<>();
    private HashSet<EnemyTechBuilding> knownEnemyTechBuildings = new HashSet<>();
    private HashSet<UnitType> techUnitResponse = new HashSet<>();
    private HashSet<BuildOrder> openingBuildOrders = new HashSet<>();
    private HashSet<BuildTransition> buildTransition = new HashSet<>();
    private HashSet<UnitType> liftableBuildings = new HashSet<>();
    private HashSet<UnitType> removeBuildings = new HashSet<>();
    private HashSet<UnitType> pivotRetainedBuildings = new HashSet<>();
    private HashMap<UnitType, Integer> unitTypeCount = new HashMap<>();
    private HashMap<UnitType, Integer> openerMoveOutCondition = new HashMap<>();

    private PriorityQueue<PlannedItem> productionQueue = new PriorityQueue<>(new BuildComparator());
    private EnemyArmyCompManager armyCompositionManager = new EnemyArmyCompManager();

    public GameState(Game game, MapInfo mapInfo) {
        this.game = game;
        this.mapInfo = mapInfo;
        this.config = new Config();

        player = game.self();

        if (game.enemy().getRace() != Race.Unknown) {
            enemyRace = game.enemy().getRace();
        }

        buildTiles = new BuildTiles(game, mapInfo);
        buildOrderManager = new BuildOrderManager();
        resourceTracking = new ResourceTracking(player, productionQueue);
        jadeBunkerPosition();
        addOpeningBuildOrders();
    }

    public void onFrame() {
        time = new Time(game.getFrameCount());

        resourceTracking.onFrame();

        swapRaceOpener();

        amendMoveOutCondition();
        moveOutConditionsMet();

        if (!hasTransitioned && shouldTransition()) {
            addBuildTransition();
            hasTransitioned = true;
        }

        if (!hasPivoted && shouldPivot()) {
            pivotBuild();
            hasPivoted = true;
        }

    }

    //Change when learning is added
    private void addOpeningBuildOrders() {
        openingBuildOrders = buildOrderManager.getOpenersForRace(enemyRace);

        for (BuildOrder bo : openingBuildOrders) {
            startingOpener = bo;
            productionQueue.addAll(bo.getBuildOrder());
            openerMoveOutCondition = bo.getMoveOutCondition(time, knownEnemyUnits, enemySupplyLost);
            liftableBuildings.addAll(bo.getLiftableBuildings());

            if (bunkerPosition == null) {
                setBunkerPosition(bo.getBunkerLocation());
            }
        }
    }

    private void swapRaceOpener() {
        HashSet<BuildOrder> raceOpeners = buildOrderManager.getOpenersForRace(enemyRace);

        if (raceOpeners.contains(startingOpener)) {
            return;
        }

        HashMap<UnitType, Integer> startedCount = new HashMap<>();

        for (PlannedItem pi : startingOpener.getBuildOrder()) {
            startedCount.merge(pi.getUnitType(), 1, Integer::sum);
        }

        for (PlannedItem pi : productionQueue) {
            if (pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getSupply() != null && pi.getSupply() > 0) {
                startedCount.merge(pi.getUnitType(), -1, Integer::sum);
            }
        }

        productionQueue.removeIf(pi -> pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getSupply() != null && pi.getSupply() > 0);

        BuildOrder previousOpener = startingOpener;
        openingBuildOrders = raceOpeners;

        for (BuildOrder bo : raceOpeners) {
            startingOpener = bo;
            HashMap<UnitType, Integer> seenCount = new HashMap<>();

            for (PlannedItem pi : bo.getBuildOrder()) {
                if (pi.getUnitType() != null) {
                    int ordinal = seenCount.merge(pi.getUnitType(), 1, Integer::sum);

                    if (ordinal <= startedCount.getOrDefault(pi.getUnitType(), 0)) {
                        continue;
                    }
                }

                productionQueue.add(pi);
            }

            liftableBuildings.clear();
            liftableBuildings.addAll(bo.getLiftableBuildings());
        }

        System.out.println("Swapping opener from " + previousOpener.getBuildOrderName() + " to " + startingOpener.getBuildOrderName() + " against " + enemyRace + " at " + time.toString());
    }

    private void addBuildTransition() {
        buildTransition = buildOrderManager.getBuildTransitions(enemyRace);

        for (BuildTransition bt : buildTransition) {           
            if (!bt.transitionsFrom(startingOpener.buildType()) && selectedPivot == null) {
                continue;
            }

            if(selectedPivot != null && !bt.transitionsFrom(selectedPivot.buildType())) {
                continue;
            }

            for (PlannedItem pi : bt.getOptionalBuildings()) {
                boolean alreadyBuiltOrQueued = unitTypeCount.getOrDefault(pi.getUnitType(), 0) > 0
                        || productionQueue.stream().anyMatch(queued -> queued.getUnitType() == pi.getUnitType());
                
                        if (!alreadyBuiltOrQueued) {
                    productionQueue.add(pi);
                }
            }

            productionQueue.addAll(bt.getTransitionBuild());
        }
    }

    private void pivotBuild() {
        for (BuildPivot bp : buildOrderManager.getBuildPivots()) {
            if (!bp.pivotsFrom(enemyOpener.getStrategyName(), enemyRace)) {
                continue;
            }

            selectedPivot = bp;
            System.out.println("Pivoting to " + selectedPivot.getBuildPivotName() + " against " + enemyOpener.getStrategyName() + " from " + startingOpener.getBuildOrderName() + " at " + time.toString());
            break;
        }

        if (selectedPivot == null) {
            return;
        }

        HashSet<UnitType> cancelableBuildings = selectedPivot.getCancelableBuildings();
        cancelableBuildings.removeAll(pivotRetainedBuildings);
        for (PlannedItem pi : productionQueue) {
            if (!cancelableBuildings.contains(pi.getUnitType())) {
                continue;
            }
            if (pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED) {
                Workers builder = pi.getAssignedBuilder();
                if (builder != null) {
                    builder.buildReset(pi, resourceTracking);
                }
            }
            else if (pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS) {
                if (pi.getBuildPosition() != null) {
                    for (Unit building : allBuildings) {
                        if (building.getType() == pi.getUnitType()
                                && building.getTilePosition().equals(pi.getBuildPosition())
                                && !building.isCompleted()) {
                            building.cancelConstruction();
                            break;
                        }
                    }
                }
                Workers builder = pi.getAssignedBuilder();
                if (builder != null && builder.getUnit().exists()) {
                    builder.setWorkerStatus(WorkerStatus.IDLE);
                    builder.setBuildingPosition(null);
                }
            }
        }
        productionQueue.removeIf(pi -> cancelableBuildings.contains(pi.getUnitType()));

        boolean retainAddedBuildings = selectedPivot.retainAddedBuildings();

        productionQueue.removeIf(pi -> {
            if (pi.getPlannedItemStatus() != PlannedItemStatus.NOT_STARTED) {
                return false;
            }

            if (retainAddedBuildings && pi.isOpenerResponseItem()) {
                return false;
            }

            return true;
        });

        int currentSupply = game.self().supplyUsed() / 2;

        ArrayList<PlannedItem> underwayItems = new ArrayList<>(productionQueue);
        ArrayList<PlannedItem> pivotBuild = selectedPivot.getPivotBuild();
        HashMap<UnitType, Integer> requiredBuildings = selectedPivot.getRequiredBuildings();
        HashSet<PlannedItem> retainedItems = new HashSet<>();

        for (UnitType buildingType : requiredBuildings.keySet()) {
            ArrayList<PlannedItem> candidates = new ArrayList<>();

            for (PlannedItem pi : pivotBuild) {
                if (pi.getPlannedItemType() != PlannedItemType.BUILDING || pi.getUnitType() != buildingType) {
                    continue;
                }

                if (pi.getSupply() <= 0 || pi.getSupply() > currentSupply) {
                    continue;
                }

                candidates.add(pi);
            }

            if (candidates.isEmpty()) {
                continue;
            }

            int provided = 0;

            for (Unit building : allBuildings) {
                if (building.exists() && building.getType() == buildingType) {
                    provided++;
                }
            }

            for (PlannedItem queued : underwayItems) {
                if (queued.getUnitType() != buildingType) {
                    continue;
                }

                if (queued.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED
                        || queued.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                    provided++;
                }
            }

            int deficit = Math.min(requiredBuildings.get(buildingType), candidates.size()) - provided;

            if (deficit <= 0) {
                continue;
            }

            candidates.sort(Comparator.comparingInt(PlannedItem::getSupply).reversed());

            for (int i = 0; i < deficit && i < candidates.size(); i++) {
                retainedItems.add(candidates.get(i));
            }
        }

        HashMap<UnitType, Integer> satisfiedBuildings = new HashMap<>();

        for (Unit building : allBuildings) {
            if (!building.exists() || !building.isCompleted()) {
                continue;
            }

            if (building.getType() == UnitType.Terran_Command_Center && building.getTilePosition().equals(player.getStartLocation())) {
                continue;
            }

            if (selectedPivot.proxyBuildings().contains(building.getType())
                    && (mapInfo.getBaseTiles().contains(building.getTilePosition())
                        || mapInfo.getNaturalTiles().contains(building.getTilePosition()))) {
                continue;
            }

            satisfiedBuildings.merge(building.getType(), 1, Integer::sum);
        }

        for (PlannedItem underway : underwayItems) {
            if (underway.getPlannedItemType() != PlannedItemType.BUILDING || underway.getUnitType() == null) {
                continue;
            }

            satisfiedBuildings.merge(underway.getUnitType(), 1, Integer::sum);
        }

        HashMap<UnitType, Integer> pivotDemand = new HashMap<>();

        for (PlannedItem pi : pivotBuild) {
            int demand = 0;

            if (pi.getPlannedItemType() == PlannedItemType.BUILDING && pi.getUnitType() != null) {
                demand = pivotDemand.getOrDefault(pi.getUnitType(), 0) + 1;
                pivotDemand.put(pi.getUnitType(), demand);
            }

            if (retainedItems.contains(pi)) {
                productionQueue.add(pi);
                continue;
            }

            if (demand > 0 && satisfiedBuildings.getOrDefault(pi.getUnitType(), 0) >= demand) {
                continue;
            }

            if (pi.getPlannedItemType() != PlannedItemType.ADDON && pi.getSupply() > 0 && pi.getSupply() <= currentSupply) {
                continue;
            }

            productionQueue.add(pi);
        }

        liftableBuildings.clear();
        liftableBuildings.addAll(selectedPivot.getLiftableBuildings());
    }

    private void setBunkerPosition(BunkerLocation bunkerLocation) {
        switch (bunkerLocation) {
            case MAIN:
                bunkerPosition = buildTiles.getMainChokeBunker();
                break;
            case NATURAL:
                bunkerPosition = buildTiles.getNaturalChokeBunker();
                break;
            default:
                bunkerPosition = null;
                break;
        }
    }

    public boolean moveOutConditionsMet() {
        if (enemyBasesGuarded) {
            return false;
        }

        for (UnitType unitType : openerMoveOutCondition.keySet()) {
            int requiredCount = openerMoveOutCondition.get(unitType);

            //Handle both tanks modes
            if (unitType == UnitType.Terran_Siege_Tank_Tank_Mode || unitType == UnitType.Terran_Siege_Tank_Siege_Mode) {
                int tankModeCount = unitTypeCount.getOrDefault(UnitType.Terran_Siege_Tank_Tank_Mode, 0);
                int siegeModeCount = unitTypeCount.getOrDefault(UnitType.Terran_Siege_Tank_Siege_Mode, 0);
                int totalTanks = tankModeCount + siegeModeCount;

                if (totalTanks < requiredCount) {
                    return false;
                }
            }
            //Group goliaths and vultures together
            else if (unitType == UnitType.Terran_Vulture) {
                int vultureCount = unitTypeCount.getOrDefault(UnitType.Terran_Vulture, 0);
                int goliathCount = unitTypeCount.getOrDefault(UnitType.Terran_Goliath, 0);
                int total = vultureCount + goliathCount;

                if (total < requiredCount) {
                    return false;
                }
            }
            else if (unitType == UnitType.Terran_Marine) {
                int marineCount = unitTypeCount.getOrDefault(UnitType.Terran_Marine, 0);
                int firebatCount = unitTypeCount.getOrDefault(UnitType.Terran_Firebat, 0);
                int total = marineCount + firebatCount;

                if (total < requiredCount) {
                    return false;
                }
            }
            else {
                if (!unitTypeCount.containsKey(unitType) || unitTypeCount.get(unitType) < requiredCount) {
                    return false;
                }
            }
        }
        
        return true;
    }

    private void amendMoveOutCondition() {
        if (enemyOpener != null) {
            HashMap<UnitType, Integer> enemyMoveOutCondition = enemyOpener.getMoveOutCondition(getCurrentBuildType(), time, knownEnemyUnits);

            if (enemyMoveOutCondition.isEmpty()) {
                if (selectedPivot != null) {
                    openerMoveOutCondition = selectedPivot.getMoveOutCondition(time, knownEnemyUnits, enemySupplyLost);
                    return;
                }
                else {
                    openerMoveOutCondition = startingOpener.getMoveOutCondition(time, knownEnemyUnits, enemySupplyLost);
                }
                return;
            }

            openerMoveOutCondition = enemyMoveOutCondition;
        }
        else {
            openerMoveOutCondition = startingOpener.getMoveOutCondition(time, knownEnemyUnits, enemySupplyLost);
        }
    }

    //Temp fix for Jade high ground bunker
    private void jadeBunkerPosition() {
        if (game.mapFileName().contains("Jade")) {
            bunkerPosition = buildTiles.getNaturalChokeBunker();
        }
    }

    public void scanPosition(Position pos) {
        CombatUnits scanner = combatUnits.stream()
                .filter(cu -> cu.getUnitType() == UnitType.Terran_Comsat_Station
                        && cu.getUnit().isCompleted()
                        && cu.getUnit().getEnergy() >= 50)
                .findFirst()
                .orElse(null);

        if (scanner == null) {
            return;
        }

        scanner.getUnit().useTech(TechType.Scanner_Sweep, pos);
    }

    public boolean isNaturalCCCompleted() {
        if (!mapInfo.isNaturalOwned()) {
            return false;
        }

        for (Unit building : allBuildings) {
            if (building.getType() == UnitType.Terran_Command_Center
                    && building.isCompleted()
                    && building.getDistance(mapInfo.getNaturalBase().getCenter()) < 100) {
                return true;
            }
        }
        return false;
    }

    private boolean shouldTransition() {
        return productionQueue.stream().noneMatch(pi -> pi.getSupply() > 0 && pi.getPlannedItemType() == PlannedItemType.BUILDING);
    }

    private boolean shouldPivot() {
        if (enemyOpener == null) {
            return false;
        }

        if (enemyRace == Race.Unknown) {
            return false;
        }

        return buildOrderManager.getBuildPivots().stream().anyMatch(bp -> bp.pivotsFrom(enemyOpener.getStrategyName(), enemyRace));
    }


    public MapInfo getBaseInfo() {
        return mapInfo;
    }

    public BuildTiles getBuildTiles() {
        return buildTiles;
    }

    public Config getConfig() {
        return config;
    }

    public HashSet<Workers> getWorkers() {
        return workers;
    }

    public HashSet<CombatUnits> getCombatUnits() {
        return combatUnits;
    }

    public PriorityQueue<PlannedItem> getProductionQueue() {
        return productionQueue;
    }

    public HashMap<UnitType, Integer> getUnitTypeCount() {
        return unitTypeCount;
    }

    public HashSet<Unit> getAllBuildings() {
        return allBuildings;
    }

    public HashSet<Unit> getProductionBuildings() {
        return productionBuildings;
    }

    public HashSet<BuildOrder> getOpeningBuildOrders() {
        return openingBuildOrders;
    }

    public BuildOrder getStartingOpener() {
        return startingOpener;
    }

    public BuildType getCurrentBuildType() {
        if (selectedPivot != null) {
            return selectedPivot.buildType();
        }

        return startingOpener.buildType();
    }

    public TilePosition getBunkerPosition() {
        return bunkerPosition;
    }

    public HashSet<EnemyUnits> getKnownEnemyUnits() {
        return knownEnemyUnits;
    }

    public HashSet<EnemyUnits> getKnownValidThreats() {
        return knownValidThreats;
    }

    public HashSet<UnitType> getTechUnitResponse() {
        return techUnitResponse;
    }

    public HashSet<EnemyTechUnits> getKnownEnemyTechUnits() {
        return knownEnemyTechUnits;
    }

    public HashSet<EnemyTechBuilding> getKnownEnemyTechBuildings() {
        return knownEnemyTechBuildings;
    }

    public EnemyUnits getStartingEnemyBase() {
        return startingEnemyBase;
    }

    public boolean isEnemyBuildingDiscovered() {
        return enemyBuildingDiscovered;
    }

    public void setEnemyBuildingDiscovered(boolean enemyBuildingDiscovered) {
        this.enemyBuildingDiscovered = enemyBuildingDiscovered;
    }

    public void setStartingEnemyBase(EnemyUnits startingEnemyBase) {
        this.startingEnemyBase = startingEnemyBase;
    }

    public EnemyUnits getEnemyScout() {
        return enemyScout;
    }

    public void setEnemyScout(EnemyUnits enemyScout) {
        this.enemyScout = enemyScout;
    }

    public void setEnemyOpener(EnemyStrategy enemyOpener) {
        this.enemyOpener = enemyOpener;

        if (enemyOpener != null) {
            pivotRetainedBuildings.addAll(enemyOpener.pivotRetainedBuildings());
        }
    }

    public EnemyStrategy getEnemyOpener() {
        return enemyOpener;
    }

    public void setOpenerLocked(boolean openerLocked) {
        this.openerLocked = openerLocked;
    }

    public boolean isOpenerLocked() {
        return openerLocked;
    }

    public HashMap<UnitType, Integer> getOpenerMoveOutCondition() {
        return openerMoveOutCondition;
    }

    public HashSet<UnitType> getLiftableBuildings() {
        return liftableBuildings;
    }

    public boolean isEnemyInBase() {
        return enemyInBase;
    }

    public void setEnemyInBase(boolean enemyInBase) {
        this.enemyInBase = enemyInBase;
    }

    public boolean isEnemyInNatural() {
        return enemyInNatural;
    }

    public void setEnemyInNatural(boolean enemyInNatural) {
        this.enemyInNatural = enemyInNatural;
    }

    public ResourceTracking getResourceTracking() {
        return resourceTracking;
    }

    public boolean enemyFlyerInBase() {
        return enemyFlyerInBase;
    }

    public void setEnemyFlyerInBase(boolean enemyFlyerInBase) {
        this.enemyFlyerInBase = enemyFlyerInBase;
    }

    public boolean getCanExpand() {
        return canExpand;
    }

    public void setCanExpand(boolean canExpand) {
        this.canExpand = canExpand;
    }

    public boolean hasDepletingBase() {
        return hasDepletingBase;
    }

    public void setHasDepletingBase(boolean hasDepletingBase) {
        this.hasDepletingBase = hasDepletingBase;
    }

    public boolean hasTransitioned() {
        return hasTransitioned;
    }

    public boolean isBeingSieged() {
        return beingSieged;
    }

    public void setBeingSieged(boolean beingSieged) {
        this.beingSieged = beingSieged;
    }

    public boolean isEnemyBasesGuarded() {
        return enemyBasesGuarded;
    }

    public void setEnemyBasesGuarded(boolean enemyBasesGuarded) {
        this.enemyBasesGuarded = enemyBasesGuarded;
    }

    public EnemyArmyCompManager getArmyCompositionManager() {
        return armyCompositionManager;
    }

    public BuildPivot getSelectedPivot() {
        return selectedPivot;
    }

    public boolean hasPivoted() {
        return hasPivoted;
    }

    public Race getEnemyRace() {
        return enemyRace;
    }

    public void setEnemyRace(Race enemyRace) {
        this.enemyRace = enemyRace;
    }

    public void setEnemySupplyLost(float enemySupplyLost) {
        this.enemySupplyLost = enemySupplyLost;
    }

    
}
