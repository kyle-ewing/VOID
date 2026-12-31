package macro;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

import bwapi.Game;
import bwapi.Player;
import bwapi.Position;
import bwapi.Race;
import bwapi.TechType;
import bwapi.TilePosition;
import bwapi.Unit;
import bwapi.UnitType;
import bwapi.UpgradeType;
import information.GameState;
import information.MapInfo;
import information.enemy.EnemyUnits;
import information.enemy.enemyopeners.EnemyStrategy;
import information.enemy.enemyopeners.EnemyStrategyName;
import information.enemy.enemytechbuildings.EnemyTechBuilding;
import information.enemy.enemytechunits.EnemyTechUnits;
import information.enemy.enemytechunits.SiegeTank;
import macro.buildorders.BuildType;
import macro.buildpivots.BuildPivot;
import map.BuildTiles;
import map.TilePositionValidator;
import map.bwemwrappers.Base;
import planner.BuildComparator;
import planner.PlannedItem;
import planner.PlannedItemStatus;
import planner.PlannedItemType;
import unitgroups.units.CombatUnits;
import unitgroups.units.WorkerStatus;
import unitgroups.units.Workers;
import util.ClosestUnit;
import util.Time;

public class ProductionManager {
    private Game game;
    private GameState gameState;
    private Player player;
    private MapInfo mapInfo;
    private TilePositionValidator tilePositionValidator;
    private BuildTiles buildTiles;
    private HashMap<UnitType, Integer> unitTypeCount;
    private HashSet<Unit> productionBuildings;
    private HashSet<Unit> allBuildings;
    private HashSet<TilePosition> reservedTurretPositions = new HashSet<>();
    private HashMap<Position, Integer> destroyedBuildingFrames = new HashMap<>();
    private HashSet<Position> excludedBuildZones = new HashSet<>();
    private HashMap<PlannedItem, Integer> deferredPriorities = new HashMap<>();
    private HashSet<EnemyStrategyName> supplyDelayedOpeners = new HashSet<>();
    private PriorityQueue<PlannedItem> productionQueue;
    private UnitProduction unitProduction;
    private ExpansionCriteria expansionCriteria;
    private TilePosition bunkerPosition = null;
    private EnemyStrategy appliedOpener = null;
    private boolean priorityStop = false;
    private boolean proxyBunkerAbandoned = false;



    public ProductionManager(Game game, Player player, MapInfo mapInfo, GameState gameState) {
        this.game = game;
        this.player = player;
        this.mapInfo = mapInfo;
        this.gameState = gameState;

        productionQueue = gameState.getProductionQueue();
        unitTypeCount = gameState.getUnitTypeCount();
        productionBuildings = gameState.getProductionBuildings();
        allBuildings = gameState.getAllBuildings();
        buildTiles = gameState.getBuildTiles();
        bunkerPosition = gameState.getBunkerPosition();

        tilePositionValidator = new TilePositionValidator(game);
        unitProduction = new UnitProduction(gameState, game);
        expansionCriteria = new ExpansionCriteria(game, player, gameState);

        initialize();
    }

    public void initialize() {
        initUnitCounts();
    }

    private void production() {
        boolean hasHighPriorityBuilding = hasHigherPriorityBuilding();
        boolean blockedByHigherPriority = false;
        boolean pendingSupplyZeroUnit = hasPendingSupplyZeroUnit();
        boolean priorityBuildingAwaitingMinerals = hasPriorityBuildingAwaitingMinerals();
        Set<UnitType> resourceBlockedResearchBuildings = new HashSet<>();
        Workers worker = null;

        List<PlannedItem> sortedQueue = new ArrayList<>(productionQueue);
        sortedQueue.sort(new BuildComparator());
        for (PlannedItem pi : sortedQueue) {
            if (pi.getPriority() <= 1 && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getPlannedItemType() == PlannedItemType.BUILDING && meetsRequirements(pi.getUnitType()) && pi.getSupply() <= player.supplyUsed() / 2) {
                priorityStop = true;
            }

            //Override stop if floating too much
            if (gameState.getResourceTracking().getAvailableMinerals() >= 500) {
                priorityStop = false;
                blockedByHigherPriority = false;
                hasHighPriorityBuilding = false;
            }

            if (blockedByHigherPriority && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getPriority() > 1) {
                continue;
            }

            //Throttle gas units but allow mineral only if enough is banked (Vessels very gas heavy and only unit worth prioritizing)
            if (pi.getPriority() <= 1 && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED
                    && pi.getPlannedItemType() == PlannedItemType.UNIT && meetsRequirements(pi.getUnitType())
                    && pi.getSupply() > player.supplyUsed() / 2) {
                if (gameState.getResourceTracking().getAvailableMinerals() >= pi.getUnitType().mineralPrice() && gameState.getResourceTracking().getAvailableGas() < pi.getUnitType().gasPrice()) {
                    priorityStop = true;
                }
            }

            if (pi.getUnitType() == UnitType.Terran_Bunker && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getBuildPosition() != null
                    && !buildTiles.isSecondBunkerTile(pi.getBuildPosition())) {
                TilePosition correctBunkerPosition = setBunkerPosition();
                if (correctBunkerPosition != null && !correctBunkerPosition.equals(pi.getBuildPosition())) {
                    if (pi.getAssignedBuilder() != null) {
                        pi.getAssignedBuilder().buildReset(pi, gameState.getResourceTracking());
                        pi.setAssignedBuilder(null);
                    }
                    pi.setBuildPosition(correctBunkerPosition);
                }
            }

            if (gameState.isEnemyInNatural() && pi.getPlannedItemStatus() != PlannedItemStatus.SCV_ASSIGNED && (pi.getBuildPosition() != null && !mapInfo.getBaseTiles().contains(pi.getBuildPosition()))) {
                priorityStop = false;
                hasHighPriorityBuilding = false;
                continue;
            }

            if (priorityStop && pi.getPriority() > 1 && (pi.getPlannedItemType() == PlannedItemType.BUILDING || pi.getPlannedItemType() == PlannedItemType.ADDON)
                    && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                continue;
            }

            if (hasHighPriorityBuilding && pi.getPlannedItemType() == PlannedItemType.UNIT
                    && pi.getPriority() > 1
                    && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                continue;
            }

            if (priorityBuildingAwaitingMinerals && pi.getPlannedItemType() == PlannedItemType.UNIT
                    && pi.getUnitType().isWorker()
                    && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                continue;
            }

            switch (pi.getPlannedItemStatus()) {
                case NOT_STARTED:
                    if (pi.getSupply() > player.supplyUsed() / 2) {
                        continue;
                    }

                    if (pi.getPlannedItemType() == PlannedItemType.UPGRADE) {
                        if (pendingSupplyZeroUnit && pi.getSupply() != 0) {
                            continue;
                        }

                        if (resourceBlockedResearchBuildings.contains(pi.getTechBuilding())) {
                            continue;
                        }

                        if (pi.getUpgradeType() != null && game.self().getUpgradeLevel(pi.getUpgradeType()) >= pi.getUpgradeLevel()) {
                            pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                            continue;
                        }

                        if (pi.getTechUpgrade() != null && game.self().hasResearched(pi.getTechUpgrade())) {
                            pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                            continue;
                        }

                        if (pi.getTechBuilding() == null) {
                            System.out.println("PlannedItem " + pi.getTechUpgrade() + " has no tech building assigned.");
                        }

                        if (!canBeResearched(pi.getTechBuilding()) || !researchBuildingAvailable(pi.getTechBuilding())) {
                            
                            continue;
                        }

                        if (pi.getTechUpgrade() != null) {
                            if (gameState.getResourceTracking().getAvailableMinerals() < pi.getTechUpgrade().mineralPrice() || gameState.getResourceTracking().getAvailableGas() < pi.getTechUpgrade().gasPrice()) {
                                blockedByHigherPriority = true;
                                resourceBlockedResearchBuildings.add(pi.getTechBuilding());
                                continue;
                            }

                            if (game.self().hasResearched(pi.getTechUpgrade())) {
                                pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                                continue;
                            }

                            researchTech(pi.getTechUpgrade());
                            pi.setPlannedItemStatus(PlannedItemStatus.IN_PROGRESS);
                        }
                        else if (pi.getUpgradeType() != null) {
                            if (!canUpgrade(pi.getUpgradeType())) {
                                continue;
                            }

                            if (gameState.getResourceTracking().getAvailableMinerals() < pi.getUpgradeType().mineralPrice()
                                    || gameState.getResourceTracking().getAvailableGas() < pi.getUpgradeType().gasPrice()) {
                                blockedByHigherPriority = true;
                                resourceBlockedResearchBuildings.add(pi.getTechBuilding());
                                continue;
                            }

                            if (game.self().getUpgradeLevel(pi.getUpgradeType()) == pi.getUpgradeLevel()) {
                                pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                                continue;
                            }

                            if (game.self().getUpgradeLevel(pi.getUpgradeType()) != pi.getUpgradeLevel() - 1) {
                                continue;
                            }

                            if (canUpgrade(pi.getUpgradeType())) {
                                researchUpgrade(pi.getUpgradeType());
                                pi.setPlannedItemStatus(PlannedItemStatus.IN_PROGRESS);
                            }
                        }
                        continue;
                    }

                    if ((gameState.getResourceTracking().getAvailableMinerals() < pi.getUnitType().mineralPrice() || gameState.getResourceTracking().getAvailableGas() < pi.getUnitType().gasPrice())
                        && meetsRequirements(pi.getUnitType()) && pi.getPlannedItemType() != PlannedItemType.ADDON) {
                        blockedByHigherPriority = true;
                        continue;
                    }

                    if (pi.getPlannedItemType() == PlannedItemType.UNIT) {
                        for (Unit productionBuilding : productionBuildings) {
                            if (productionBuilding.canTrain(pi.getUnitType()) && !productionBuilding.isTraining()) {
                                productionBuilding.train(pi.getUnitType());
                                pi.setProductionBuilding(productionBuilding);
                                pi.setPlannedItemStatus(PlannedItemStatus.IN_PROGRESS);
                                break;
                            }
                        }
                    }
                    else if (pi.getPlannedItemType() == PlannedItemType.BUILDING) {
                        if (!meetsRequirements(pi.getUnitType())) {
                            boolean noLargeTiles = pi.getUnitType().tileHeight() == 3 && pi.getUnitType().tileWidth() == 4 && buildTiles.getLargeBuildTiles().isEmpty() && buildTiles.getLargeBuildTilesNoGap().isEmpty();
                            boolean noMediumTiles = pi.getUnitType().tileHeight() == 2 && pi.getUnitType().tileWidth() == 3 && buildTiles.getMediumBuildTiles().isEmpty();
                            if (noLargeTiles || noMediumTiles) {
                                pi.setSupply(0);
                            }
                            priorityStop = false;
                            blockedByHigherPriority = false;
                            continue;
                        }

                        if (pi.getBuildPosition() == null) {
                            if (pi.getUnitType() == UnitType.Terran_Refinery) {
                                setRefineryPosition(pi);
                            }
                            else if (pi.getUnitType() == UnitType.Terran_Command_Center) {
                                setCommandCenterPosition(pi);
                            }
                            else {
                                setBuildingPosition(pi);
                            }

                            //Skip over if out of tiles
                            if (pi.getBuildPosition() == null) {
                                hasHighPriorityBuilding = false;
                                if (pi.getPriority() <= 1) {
                                    priorityStop = false;
                                }
                                if (pi.getUnitType() != UnitType.Terran_Command_Center) {
                                    pi.setSupply(0);
                                }
                                continue;
                            }
                        }

                        if (pi.getBuildPosition() != null && pi.getAssignedBuilder() == null) {
                            boolean preferAttacking = !mapInfo.getBaseTiles().contains(pi.getBuildPosition()) && !mapInfo.getNaturalTiles().contains(pi.getBuildPosition());
                            worker = ClosestUnit.findClosestWorker(pi.getBuildPosition().toPosition(), gameState.getWorkers(), mapInfo.getPathFinding(), preferAttacking);
                            pi.setAssignedBuilder(worker);
                        }

                        if (pi.getAssignedBuilder() != null) {
                            worker = pi.getAssignedBuilder();

                            if ((worker.getWorkerStatus() == WorkerStatus.MINERALS || worker.getWorkerStatus() == WorkerStatus.ATTACKING) && worker.getUnit().canBuild(pi.getUnitType())) {
                                if (pi.getUnitType() == UnitType.Terran_Supply_Depot) {
                                    pi.setResetCounter(pi.getResetCounter() + 1);

                                    if (pi.getResetCounter() > 3) {
                                        buildTiles.getMediumBuildTiles().remove(pi.getBuildPosition());
                                        pi.setBuildPosition(null);
                                        pi.setAssignedBuilder(null);
                                        pi.setResetCounter(0);
                                        continue;
                                    }
                                }

                                worker.build(pi, gameState.getResourceTracking());
                            }
                            else if (worker.getWorkerStatus() != WorkerStatus.MINERALS && worker.getWorkerStatus() != WorkerStatus.ATTACKING) {
                                pi.setAssignedBuilder(null);
                                continue;
                            }
                        }
                    }
                    else if (pi.getPlannedItemType() == PlannedItemType.ADDON) {
                        for (Unit productionBuilding : productionBuildings) {
                            if (productionBuilding.canBuildAddon(pi.getUnitType()) && !productionBuilding.isTraining() && productionBuilding.getAddon() == null) {
                                if (productionQueue.stream().anyMatch(plannedItem -> plannedItem.getAddOnParent() == productionBuilding && plannedItem != pi) ) {
                                    continue;
                                }

                                if (buildTiles.isAddonPositionBlocked(productionBuilding.getTilePosition())) {
                                    continue;
                                }

                                pi.setAddOnParent(productionBuilding);

                                if (pi.getAddOnParent() != null && pi.getAddOnParent().getType() == UnitType.Terran_Command_Center && !ccOnLocation(pi)) {
                                    continue;
                                }

                                productionBuilding.buildAddon(pi.getUnitType());
                                pi.setPlannedItemStatus(PlannedItemStatus.IN_PROGRESS);
                                break;
                            }
                        }
                    }

                    //check requirements again in case tiles run out before building starts
                    if ((pi.getPriority() <= 1 && pi.getPlannedItemStatus() != PlannedItemStatus.NOT_STARTED) || (pi.getPlannedItemType() == PlannedItemType.BUILDING && !meetsRequirements(pi.getUnitType()))) {
                        priorityStop = false;
                    }

                    break;

                case SCV_ASSIGNED:
                    worker = pi.getAssignedBuilder();

                    if (worker == null || worker.getUnit() == null || !worker.getUnit().exists()) {
                        gameState.getResourceTracking().unreserveResources(pi.getUnitType());
                        pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                        pi.setAssignedBuilder(null);
                        break;
                    }

                    if (pi.getUnitType() == UnitType.Terran_Bunker && worker.getWorkerStatus() == WorkerStatus.MOVING_TO_BUILD
                            && !buildingInProduction(pi.getBuildPosition(), pi.getUnitType())
                            && !buildTiles.isSecondBunkerTile(pi.getBuildPosition())) {
                        TilePosition correctBunkerPosition = setBunkerPosition();
                        if (correctBunkerPosition != null && !correctBunkerPosition.equals(pi.getBuildPosition())) {
                            pi.setBuildPosition(correctBunkerPosition);

                            boolean preferAttacking = !mapInfo.getBaseTiles().contains(pi.getBuildPosition()) && !mapInfo.getNaturalTiles().contains(pi.getBuildPosition());
                            Workers closestWorker = ClosestUnit.findClosestWorker(pi.getBuildPosition().toPosition(), gameState.getWorkers(), mapInfo.getPathFinding(), preferAttacking);
                            Position walkableGoal = mapInfo.getPathFinding().findNearestWalkable(pi.getBuildPosition().toPosition());

                            if (closestWorker != null && walkableGoal != null) {
                                List<Position> currentBuilderPath = mapInfo.getPathFinding().findPath(worker.getUnit().getPosition(), walkableGoal);
                                List<Position> closestWorkerPath = mapInfo.getPathFinding().findPath(closestWorker.getUnit().getPosition(), walkableGoal);

                                if (closestWorkerPath != null && !closestWorkerPath.isEmpty()
                                        && (currentBuilderPath == null || currentBuilderPath.isEmpty() || closestWorkerPath.size() < currentBuilderPath.size())) {
                                    worker.buildReset(pi, gameState.getResourceTracking());
                                    pi.setAssignedBuilder(null);
                                    continue;
                                }
                            }

                            worker.setBuildingPosition(pi.getBuildPosition().toPosition());
                            worker.getUnit().move(pi.getBuildPosition().toPosition());
                        }
                    }

                    if (worker == pi.getAssignedBuilder() && worker.getWorkerStatus() == WorkerStatus.MOVING_TO_BUILD) {
                        if (worker.getUnit().getDistance(pi.getBuildPosition().toPosition()) < 224) {
                            if (pi.getUnitType() == UnitType.Terran_Command_Center
                                    && worker.getNearTargetFrameCount() > 72) {
                                gameState.scanPosition(pi.getBuildPosition().toPosition());
                                worker.setWorkerStatus(WorkerStatus.CLEARINGMINE);
                                worker.setIdleClock(0);
                            }
                            else {
                                worker.getUnit().build(pi.getUnitType(), pi.getBuildPosition());
                            }
                        }

                        if (mapInfo.getBaseTiles().contains(pi.getBuildPosition()) && worker.getWorkerStatus() == WorkerStatus.MOVING_TO_BUILD) {
                            if (worker.getBuildFrameCount() > 420) {
                                worker.buildReset(pi, gameState.getResourceTracking());
                            }
                        }
                        else if (mapInfo.getNaturalTiles().contains(pi.getBuildPosition()) && worker.getWorkerStatus() == WorkerStatus.MOVING_TO_BUILD) {
                            if (worker.getBuildFrameCount() > 600) {
                                worker.buildReset(pi, gameState.getResourceTracking());
                            }
                        }
                    }

                    if (worker.getWorkerStatus() == WorkerStatus.MINERALS) {
                        worker.buildReset(pi, gameState.getResourceTracking());
                    }

                    if (worker.getWorkerStatus() == WorkerStatus.STUCK || worker.getWorkerStatus() == WorkerStatus.REPAIRING || worker.getWorkerStatus() == WorkerStatus.DEFEND) {
                        gameState.getResourceTracking().unreserveResources(pi.getUnitType());
                        pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                        pi.setAssignedBuilder(null);
                    }

                    if (buildingInProduction(pi.getBuildPosition(), pi.getUnitType())) {
                        gameState.getResourceTracking().unreserveResources(pi.getUnitType());
                        pi.setPlannedItemStatus(PlannedItemStatus.IN_PROGRESS);

                        if (pi.getAssignedBuilder() != null && worker.getUnitID() == pi.getAssignedBuilder().getUnitID()) {
                            worker.setWorkerStatus(WorkerStatus.BUILDING);
                        }
                    }
                    break;

                case IN_PROGRESS:
                    if (pi.getPlannedItemType() == PlannedItemType.BUILDING) {
                        if (pi.getAssignedBuilder() != null) {
                            worker = pi.getAssignedBuilder();
                        }

                        for (Unit building : allBuildings) {
                            if (building.getType() == pi.getUnitType() && building.getTilePosition().equals(pi.getBuildPosition()) && building.isCompleted()) {
                                pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);

                                if (worker.getWorkerStatus() == WorkerStatus.BUILDING) {
                                    worker.setBuildingPosition(null);
                                    worker.setWorkerStatus(WorkerStatus.IDLE);
                                }

                                break;
                            }
                        }

                        boolean builderHasDied = true;
                        for (Workers workers : gameState.getWorkers()) {
                            if (workers == pi.getAssignedBuilder()) {
                                builderHasDied = false;
                                break;
                            }
                        }

                        if (builderHasDied) {
                            boolean preferAttacking = !mapInfo.getBaseTiles().contains(pi.getBuildPosition()) && !mapInfo.getNaturalTiles().contains(pi.getBuildPosition());
                            Workers replacement = ClosestUnit.findClosestWorker(pi.getBuildPosition().toPosition(), gameState.getWorkers(), mapInfo.getPathFinding(), preferAttacking);
                            if (replacement != null) {
                                pi.setAssignedBuilder(replacement);
                                pi.setResetCounter(0);
                                replacement.setWorkerStatus(WorkerStatus.MOVING_TO_BUILD);
                            }
                        }

                        if (pi.getAssignedBuilder() == null || pi.getBuildPosition() == null) {
                            continue;
                        }

                        for (Unit building : player.getUnits()) {
                            if (!building.isCompleted() && building.getType() == pi.getUnitType() && !building.isBeingConstructed()) {
                                Position builderPosition = pi.getAssignedBuilder().getUnit().getPosition();

                                if (pi.getLastBuilderPosition() != null && builderPosition.equals(pi.getLastBuilderPosition())) {
                                    pi.setResetCounter(pi.getResetCounter() + 1);
                                }
                                else {
                                    pi.setResetCounter(0);
                                }

                                pi.setLastBuilderPosition(builderPosition);

                                if (pi.getResetCounter() > 600) {
                                    Workers staleBuilder = pi.getAssignedBuilder();
                                    HashSet<Workers> candidates = new HashSet<>(gameState.getWorkers());
                                    candidates.remove(staleBuilder);
                                    boolean preferAttacking = !mapInfo.getBaseTiles().contains(pi.getBuildPosition()) && !mapInfo.getNaturalTiles().contains(pi.getBuildPosition());
                                    Workers replacement = ClosestUnit.findClosestWorker(pi.getBuildPosition().toPosition(), candidates, mapInfo.getPathFinding(), preferAttacking);
                                    pi.setResetCounter(0);

                                    if (replacement != null) {
                                        staleBuilder.setWorkerStatus(WorkerStatus.STUCK);
                                        pi.setAssignedBuilder(replacement);
                                        replacement.setWorkerStatus(WorkerStatus.MOVING_TO_BUILD);
                                    }
                                }

                                pi.getAssignedBuilder().getUnit().rightClick(building);
                                break;
                            }

                            if (building.isBeingConstructed() && pi.getAssignedBuilder().getUnit().isConstructing()) {
                                if (worker.getUnit().getID() == pi.getAssignedBuilder().getUnitID()) {
                                    worker.setWorkerStatus(WorkerStatus.BUILDING);
                                    break;
                                }

                            }
                        }
                    }

                    if (pi.getPlannedItemType() == PlannedItemType.UPGRADE) {
                        if (pi.getUpgradeType() != null) {
                            if (game.self().getUpgradeLevel(pi.getUpgradeType()) == pi.getUpgradeLevel()) {
                                pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                            }

                            if (!isUpgrading(pi.getUpgradeType()) && game.self().getUpgradeLevel(pi.getUpgradeType()) < pi.getUpgradeLevel()) {
                                pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                            }
                        }
                        else if (pi.getTechUpgrade() != null) {
                            if (game.self().hasResearched(pi.getTechUpgrade())) {
                                pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                            }

                            if (!researchBuildingAvailable(pi.getTechUpgrade()) && !game.self().hasResearched(pi.getTechUpgrade())) {
                                pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                            }
                        }
                    }

                    if (pi.getPlannedItemType() == PlannedItemType.ADDON) {
                        if (pi.getAddOnParent() == null || pi.getAddOnParent().getAddon() == null) {
                            pi.setResetCounter(pi.getResetCounter() + 1);

                            if (pi.getResetCounter() > 64) {
                                pi.setResetCounter(0);
                                pi.setAddOnParent(null);
                                pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                            }
                            continue;
                        }

                        if (pi.getAddOnParent() != null && pi.getAddOnParent().getAddon().isCompleted()) {
                            pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                            break;
                        }
                    }

                    for (Unit productionBuilding : productionBuildings) {
                        if (pi.getProductionBuilding() == productionBuilding && !productionBuilding.isTraining()) {
                            pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
                            break;
                        }
                    }
                    break;

                case COMPLETE:
                    break;
            }
        }

        priorityStop = false;
        productionQueue.removeIf(pi -> pi.getPlannedItemStatus() == PlannedItemStatus.COMPLETE);
    }

    private void addToQueue(UnitType unitType, PlannedItemType plannedItemType, int priority) {
        productionQueue.add(new PlannedItem(unitType, 0, plannedItemType, priority));
    }

    private void addToQueue(UnitType unitType, int supply, PlannedItemType plannedItemType, int priority) {
        productionQueue.add(new PlannedItem(unitType, supply, plannedItemType, priority));
    }

    private void addToQueue(UnitType unitType, PlannedItemType plannedItemType,  TilePosition buildPosition, int priority) {
        productionQueue.add(new PlannedItem(unitType, 0, plannedItemType, buildPosition, priority));
    }

    private void addToQueue(UnitType unitType, PlannedItemType plannedItemType, int priority, boolean needsAddon) {
        productionQueue.add(new PlannedItem(unitType, plannedItemType, priority , needsAddon));
    }

    private void addAddOn(UnitType unitType, int priority) {
        productionQueue.add(new PlannedItem(unitType, 0, PlannedItemType.ADDON, priority));
    }

    private boolean hasHigherPriorityBuilding() {
        for (PlannedItem pi : productionQueue) {
            if ((pi.getPlannedItemType() == PlannedItemType.BUILDING) && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getSupply() <= player.supplyUsed() / 2 && meetsRequirements(pi.getUnitType()) && pi.getPriority() < 3) {
                if (gameState.isEnemyInNatural() && pi.getUnitType() == UnitType.Terran_Command_Center) {
                    continue;
                }

                return true;
            }
            else if (pi.getPlannedItemType() == PlannedItemType.UPGRADE && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED && pi.getSupply() <= player.supplyUsed() / 2 && researchBuildingAvailable(pi.getTechBuilding())) {
                if (pi.getUpgradeType() != null && canUpgrade(pi.getUpgradeType())) {
                    return true;
                }
                else if (pi.getTechUpgrade() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasPriorityBuildingAwaitingMinerals() {
        for (PlannedItem pi : productionQueue) {
            if (pi.getPlannedItemType() == PlannedItemType.BUILDING
                    && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED
                    && pi.getPriority() <= 1
                    && pi.getSupply() <= player.supplyUsed() / 2
                    && meetsRequirements(pi.getUnitType())
                    && gameState.getResourceTracking().getAvailableMinerals() < pi.getUnitType().mineralPrice()) {
                return true;
            }
        }
        return false;
    }

    //Unplanned depot additions to the queue
    private void addSupplyDepot() {
        int usedSupply = game.self().supplyUsed() / 2;
        int totalSupply = game.self().supplyTotal() / 2;
        int freeSupply = totalSupply - usedSupply;

        if (!isDepotInQueue()) {

            if (totalSupply >= 200) {
                return;
            }

            if (freeSupply <= 6 && totalSupply >= 100 && buildTiles.getMediumBuildTiles().size() >= 3) {
                addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
                addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
                addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
            }
            else if (freeSupply <= 5 && buildTiles.getMediumBuildTiles().size() >= 2) {
                addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
                addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
            }

            if (freeSupply <= 4 && buildTiles.getMediumBuildTiles().size() == 1) {
                addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
            }
        }
        else if (freeSupply < 2 && productionQueue.stream()
                .anyMatch(pi -> pi.getUnitType() != null && pi.getUnitType() == UnitType.Terran_Command_Center && pi.getSupply() >= usedSupply)
                && productionQueue.stream().noneMatch(pi -> pi.getUnitType() != null && pi.getUnitType() == UnitType.Terran_Supply_Depot && pi.getSupply() <= usedSupply)
                && productionQueue.stream().noneMatch(pi -> pi.getUnitType() != null && pi.getUnitType() == UnitType.Terran_Supply_Depot
                        && (pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED || pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS))
                && gameState.isEnemyInNatural()) {
            addToQueue(UnitType.Terran_Supply_Depot, PlannedItemType.BUILDING, 1);
        }
    }

    private void addProductionBuilding(UnitType unitType, int priority) {
        if (buildTiles.getLargeBuildTiles().isEmpty() && buildTiles.getLargeBuildTilesNoGap().isEmpty()) {
            return;
        }

        int currentlyBuilding = (int) productionQueue.stream().filter(pi -> pi.getUnitType() != null && pi.getUnitType().tileHeight() == 3 && pi.getUnitType().tileWidth() == 4 && (pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED || pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS)).count();

        if (buildTiles.getLargeBuildTiles().size() + buildTiles.getLargeBuildTilesNoGap().size() == currentlyBuilding) {
            return;
        }

        addToQueue(unitType, PlannedItemType.BUILDING, priority);
    }

    private void addExpansion() {
        if (!gameState.getCanExpand()) {
            return;
        }

        boolean ccAlreadyQueued = productionQueue.stream()
                .anyMatch(pi -> pi.getUnitType() == UnitType.Terran_Command_Center
                        && pi.getPlannedItemStatus() != PlannedItemStatus.COMPLETE);

        if (!ccAlreadyQueued) {
            addToQueue(UnitType.Terran_Command_Center, PlannedItemType.BUILDING, 4);
        }

        gameState.setCanExpand(false);
    }

    private void addCCTurret(Unit unit) {
        TilePosition turretPosition = null;
        Base newBase = null;

        if (unit.getTilePosition().equals(buildTiles.getMainBaseCCTile())) {
            return;
        }

        for (Base base : mapInfo.getMapBases()) {
            if (base.getLocation().getDistance(unit.getTilePosition()) < 10) {
                newBase = base;
                break;
            }
        }

        if (newBase != null) {
            if (newBase == mapInfo.getStartingBase()) {
                return;
            }
            else if (newBase == mapInfo.getNaturalBase() && !tileTaken(buildTiles.getNaturalChokeTurret())) {
                turretPosition = buildTiles.getNaturalChokeTurret();
            }
            else {
                turretPosition = buildTiles.getMineralLineTurrets().get(newBase);
            }
        }

        if (turretPosition != null) {
            addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, turretPosition, 4);
        }
    }

    private void scvProduction() {
        int ownedBases = mapInfo.getOwnedBases().size();
        int completedCCs = unitTypeCount.getOrDefault(UnitType.Terran_Command_Center, 0);
        int workerCap = Math.min(24 * Math.max(ownedBases, completedCCs), 72);

        //temp fix
        if (gameState.getEnemyOpener() != null) {
            if (gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.GASSTEAL && !gameState.moveOutConditionsMet() && gameState.getEnemyRace() == Race.Zerg) {
                workerCap = 12;
            }
            else if ((gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.NEXUSFIRST
                    || gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.CCFIRST)
                    && new Time(game.getFrameCount()).lessThanOrEqual(new Time(3, 30))) {
                workerCap = 14;
            }
            else if (gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.FOURPOOL
                    && new Time(game.getFrameCount()).greaterThan(new Time(2, 0)) 
                    && new Time(game.getFrameCount()).lessThanOrEqual(new Time(2, 30))) {
                workerCap = 11;
            }
            else if (gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.NINEPOOLSPEEDLING
                    && new Time(game.getFrameCount()).greaterThan(new Time(4, 10)) 
                    && new Time(game.getFrameCount()).lessThanOrEqual(new Time(5, 0))) {
                workerCap = 16;
            }
        }

        if (unitTypeCount.get(UnitType.Terran_SCV) >= workerCap) {
            return;
        }

        long notStartedSCVs = productionQueue.stream()
                .filter(pi -> pi.getUnitType() == UnitType.Terran_SCV
                        && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED)
                .count();

        long idleCCs = productionBuildings.stream()
                .filter(b -> b.getType() == UnitType.Terran_Command_Center && !b.isTraining())
                .count();

        long scvsToQueue = idleCCs - notStartedSCVs;

        for (long i = 0; i < scvsToQueue; i++) {
            if (ownedBases == 1) {
                if (unitTypeCount.get(UnitType.Terran_SCV) < 20 && new Time(game.getFrameCount()).greaterThan(new Time(3, 45))
                        || unitTypeCount.get(UnitType.Terran_SCV) < 24 && new Time(game.getFrameCount()).greaterThan(new Time(6, 0))) {
                    addToQueue(UnitType.Terran_SCV, PlannedItemType.UNIT, 1);
                }
                else {
                    addToQueue(UnitType.Terran_SCV, PlannedItemType.UNIT, 2);
                }
            }
            else {
                if (unitTypeCount.get(UnitType.Terran_SCV) < 48) {
                    addToQueue(UnitType.Terran_SCV, PlannedItemType.UNIT, 2);
                }
                else {
                    addToQueue(UnitType.Terran_SCV, PlannedItemType.UNIT, 3);
                }
            }
        }
    }

    private boolean isDepotInQueue() {
        if (buildTiles.getMediumBuildTiles().isEmpty()) {
            return true;
        }

        for (PlannedItem pi : productionQueue) {
            if (pi.getUnitType() == UnitType.Terran_Supply_Depot) {
                return true;
            }

//            if (pi.getUnitType() == UnitType.Terran_Command_Center) {
//                return true;
//            }
        }
        return false;
    }

    private void setRefineryPosition(PlannedItem pi) {
        for (Base base : mapInfo.getOwnedBases()) {
            if (!mapInfo.getGeyserTiles().containsKey(base)) {
                continue;
            }

            if (base.getGeysers().isEmpty()) {
                continue;
            }

            TilePosition geyserTile = mapInfo.getGeyserTiles().get(base);

            if (buildingInProduction(geyserTile, UnitType.Terran_Refinery)) {
                continue;
            }

            if (hasPositionInQueue(geyserTile)) {
                continue;
            }

            pi.setBuildPosition(geyserTile);
            break;
        }
    }

    private boolean hasWalkablePerimeter(TilePosition tile, UnitType unitType) {
        int w = unitType.tileWidth();
        int h = unitType.tileHeight();
        int tx = tile.getX();
        int ty = tile.getY();

        for (int x = tx - 1; x <= tx + w; x++) {
            if (tilePositionValidator.isWalkable(new TilePosition(x, ty - 1))) return true;
            if (tilePositionValidator.isWalkable(new TilePosition(x, ty + h))) return true;
        }
        for (int y = ty; y < ty + h; y++) {
            if (tilePositionValidator.isWalkable(new TilePosition(tx - 1, y))) return true;
            if (tilePositionValidator.isWalkable(new TilePosition(tx + w, y))) return true;
        }
        return false;
    }

    private double distanceToExcludedZone(TilePosition tilePosition, UnitType unitType) {
        double closestZoneDistance = Integer.MAX_VALUE;

        if (tilePosition == null || unitType == null) {
            return closestZoneDistance;
        }

        Position candidateCenter = new Position(tilePosition.getX() * 32 + unitType.tileWidth() * 16, tilePosition.getY() * 32 + unitType.tileHeight() * 16);

        for (Position zoneCenter : excludedBuildZones) {
            double zoneDistance = zoneCenter.getDistance(candidateCenter);

            if (zoneDistance < closestZoneDistance) {
                closestZoneDistance = zoneDistance;
            }
        }

        return closestZoneDistance;
    }

    private void setBuildingPosition(PlannedItem pi) {
        TilePosition cloestBuildTile = null;
        int distanceFromSCV = Integer.MAX_VALUE;
        TilePosition fallbackTile = null;
        double fallbackZoneDistance = -1;

        if (pi.getUnitType().tileHeight() == 3 && pi.getUnitType().tileWidth() == 4) {
            if (buildTiles.getLargeBuildTiles().isEmpty() && buildTiles.getLargeBuildTilesNoGap().isEmpty() && pi.getUnitType().canBuildAddon()) {
                return;
            }

            if ((pi.getUnitType().canBuildAddon() && pi.needsAddon()) || buildTiles.getLargeBuildTilesNoGap().isEmpty()) {
                for (TilePosition tilePosition : buildTiles.getLargeBuildTiles()) {
                    if (tileTaken(tilePosition)) {
                        continue;
                    }

                    if (!hasWalkablePerimeter(tilePosition, pi.getUnitType())) {
                        continue;
                    }

                    double zoneDistance = distanceToExcludedZone(tilePosition, pi.getUnitType());
                    if (zoneDistance <= 150) {
                        if (zoneDistance > fallbackZoneDistance) {
                            fallbackZoneDistance = zoneDistance;
                            fallbackTile = tilePosition;
                        }
                        continue;
                    }

                    int distance = tilePosition.getApproxDistance(mapInfo.getStartingBase().getLocation());

                    if (distance < distanceFromSCV) {
                        distanceFromSCV = distance;
                        cloestBuildTile = tilePosition;
                    }
                }

                //Use no gap tiles if no other large tiles are available
                if (cloestBuildTile == null) {
                    for (TilePosition tilePosition : buildTiles.getLargeBuildTilesNoGap()) {
                        if (tileTaken(tilePosition)) {
                            continue;
                        }

                        if (!hasWalkablePerimeter(tilePosition, pi.getUnitType())) {
                            continue;
                        }

                        double zoneDistance = distanceToExcludedZone(tilePosition, pi.getUnitType());
                        if (zoneDistance <= 150) {
                            if (zoneDistance > fallbackZoneDistance) {
                                fallbackZoneDistance = zoneDistance;
                                fallbackTile = tilePosition;
                            }
                            continue;
                        }

                        int distance = tilePosition.getApproxDistance(mapInfo.getStartingBase().getLocation());

                        if (distance < distanceFromSCV) {
                            distanceFromSCV = distance;
                            cloestBuildTile = tilePosition;
                        }
                    }
                }
            }
            else {
                for (TilePosition tilePosition : buildTiles.getLargeBuildTilesNoGap()) {
                    if (tileTaken(tilePosition)) {
                        continue;
                    }

                    if (!hasWalkablePerimeter(tilePosition, pi.getUnitType())) {
                        continue;
                    }

                    double zoneDistance = distanceToExcludedZone(tilePosition, pi.getUnitType());
                    if (zoneDistance <= 150) {
                        if (zoneDistance > fallbackZoneDistance) {
                            fallbackZoneDistance = zoneDistance;
                            fallbackTile = tilePosition;
                        }
                        continue;
                    }

                    int distance = tilePosition.getApproxDistance(mapInfo.getStartingBase().getLocation());

                    if (distance < distanceFromSCV) {
                        distanceFromSCV = distance;
                        cloestBuildTile = tilePosition;
                    }
                }
            }

            if (cloestBuildTile == null) {
                cloestBuildTile = fallbackTile;
            }
            pi.setBuildPosition(cloestBuildTile);

        }
        else if (pi.getUnitType().tileHeight() == 2 && pi.getUnitType().tileWidth() == 3) {
            if (buildTiles.getMediumBuildTiles().isEmpty()) {
                return;
            }

            if (pi.getUnitType() == UnitType.Terran_Bunker) {
                pi.setBuildPosition(setBunkerPosition());
                return;
            }

            if (pi.getUnitType() == UnitType.Terran_Supply_Depot) {
                TilePosition naturalBunkerDepot = buildTiles.getNaturalBunkerDepotPosition();
                if (naturalBunkerDepot != null && !tileTaken(naturalBunkerDepot)
                        && unitTypeCount.get(UnitType.Terran_Supply_Depot) >= 2
                        && gameState.getEnemyRace() == Race.Protoss
                        && mapInfo.hasBunkerInNatural()) {
                    boolean depotAlreadyBuilt = allBuildings.stream()
                            .anyMatch(b -> b.getType() == UnitType.Terran_Supply_Depot
                                    && b.getTilePosition().equals(naturalBunkerDepot));
                    if (!depotAlreadyBuilt) {
                        pi.setBuildPosition(naturalBunkerDepot);
                        return;
                    }
                }
            }

            int mediumBuildingsBuilt = (int) allBuildings.stream()
                    .filter(u -> u.getType().tileWidth() == 3 && u.getType().tileHeight() == 2)
                    .count();

            boolean useFurthest = mediumBuildingsBuilt > 4;
            if (useFurthest) {
                distanceFromSCV = Integer.MIN_VALUE;
            }

            for (TilePosition tilePosition : buildTiles.getMediumBuildTiles()) {
                if (tileTaken(tilePosition)) {
                    continue;
                }

                if (!hasWalkablePerimeter(tilePosition, pi.getUnitType())) {
                    continue;
                }

                double zoneDistance = distanceToExcludedZone(tilePosition, pi.getUnitType());
                if (zoneDistance <= 150) {
                    if (zoneDistance > fallbackZoneDistance) {
                        fallbackZoneDistance = zoneDistance;
                        fallbackTile = tilePosition;
                    }
                    continue;
                }

                int distance = tilePosition.getApproxDistance(mapInfo.getStartingBase().getLocation());

                if (useFurthest) {
                    if (distance > distanceFromSCV) {
                        distanceFromSCV = distance;
                        cloestBuildTile = tilePosition;
                    }
                }
                else {
                    if (distance < distanceFromSCV) {
                        distanceFromSCV = distance;
                        cloestBuildTile = tilePosition;
                    }
                }
            }

            if (cloestBuildTile == null) {
                cloestBuildTile = fallbackTile;
            }
            pi.setBuildPosition(cloestBuildTile);
        }
        else {
            TilePosition bunkerTile = currentBunkerTile();

            if ((mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural() || (bunkerTile != null && mapInfo.getNaturalTiles().contains(bunkerTile))) && buildTiles.getNaturalChokeTurret() != null && !reservedTurretPositions.contains(buildTiles.getNaturalChokeTurret())) {
                reservedTurretPositions.add(buildTiles.getNaturalChokeTurret());
                pi.setBuildPosition(buildTiles.getNaturalChokeTurret());
            }
            else if (buildTiles.getMainChokeTurret() != null && !reservedTurretPositions.contains(buildTiles.getMainChokeTurret())) {
                reservedTurretPositions.add(buildTiles.getMainChokeTurret());
                pi.setBuildPosition(buildTiles.getMainChokeTurret());
            }
            else {
                pi.setPlannedItemStatus(PlannedItemStatus.COMPLETE);
            }
        }
    }

    private void setCommandCenterPosition(PlannedItem pi) {
        if (!mapInfo.getOrderedExpansions().isEmpty() && mapInfo.getOrderedExpansions().get(0) == mapInfo.getNaturalBase()) {
            Base natural = mapInfo.getNaturalBase();

            if (gameState.getEnemyOpener() != null && gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.TWOGATE) {
                pi.setBuildPosition(buildTiles.getMainBaseCCTile());
                mapInfo.getOrderedExpansions().remove(natural);
                return;
            }

            if (gameState.isEnemyInNatural() && !mapInfo.hasBunkerInNatural()) {
                pi.setBuildPosition(buildTiles.getMainBaseCCTile());
                mapInfo.getOrderedExpansions().remove(natural);
                return;
            }

            if (!mapInfo.hasBunkerInNatural()) {
                if (gameState.getEnemyOpener() != null
                        && gameState.getEnemyOpener().canExpandSafely()
                        && !gameState.getEnemyOpener().isStrategyDefended()) {
                    pi.setBuildPosition(buildTiles.getMainBaseCCTile());
                    mapInfo.getOrderedExpansions().remove(natural);
                    return;
                }

                if (mapInfo.getNaturalChoke() != null) {
                    for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                        if (enemyUnit.getEnemyPosition() == null) {
                            continue;
                        }

                        UnitType enemyType = enemyUnit.getEnemyType();
                        if (!enemyType.isFlyer() && !enemyType.isWorker()
                                && enemyUnit.getEnemyPosition().getDistance(mapInfo.getNaturalChoke().getCenter()) <= 750) {
                            pi.setBuildPosition(buildTiles.getMainBaseCCTile());
                            mapInfo.getOrderedExpansions().remove(natural);
                            return;
                        }
                    }
                }
            }

            if (!tilePositionValidator.isBuildable(natural.getLocation(), UnitType.Terran_Command_Center)) {
                return;
            }
            pi.setBuildPosition(natural.getLocation());
            mapInfo.getOrderedExpansions().remove(natural);
            return;
        }

        Base best = mapInfo.scoredBestExpansion(gameState.getStartingOpener().getBuildOrderName(), gameState.getKnownEnemyUnits());
        if (best == null) {
            return;
        }
        if (!tilePositionValidator.isBuildable(best.getLocation(), UnitType.Terran_Command_Center)) {
            return;
        }
        pi.setBuildPosition(best.getLocation());
    }

    private TilePosition setBunkerPosition() {
        if (gameState.getEnemyOpener() != null) {

            //TODO: update this to check elevation instead of hardcoding jade
            if (game.mapFileName().contains("Jade")
                    && (gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.CANNONRUSH
                    || gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.BUNKERRUSH)) {
                return buildTiles.getNaturalChokeBunker();
            }

            switch (gameState.getEnemyOpener().getStrategyName()) {
                case CANNONRUSH:
                case FOURRAX:
                case SCVRUSH:
                case DOUBLEEIGHTRAX:
                    return buildTiles.getMainChokeBunker();
                case NINEPOOL:
                case NINEPOOLSPEEDLING:
                    if (buildTiles.getMainChokeBunker() != null && buildTiles.getCloseBunkerTile() != null) {
                        for (Unit building : allBuildings) {
                            if (building.getType() == UnitType.Terran_Bunker
                                    && !building.isCompleted()
                                    && building.getTilePosition().equals(buildTiles.getMainChokeBunker())
                                    && building.getRemainingBuildTime() * 2 <= building.getType().buildTime()) {
                                return buildTiles.getMainChokeBunker();
                            }
                        }

                        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                            if (enemyUnit.getEnemyType() != UnitType.Zerg_Zergling || enemyUnit.getEnemyPosition() == null) {
                                continue;
                            }

                            if (enemyUnit.getEnemyPosition().getDistance(buildTiles.getMainChokeBunker().toPosition()) < 800) {
                                return buildTiles.getCloseBunkerTile();
                            }
                        }
                    }

                    return buildTiles.getMainChokeBunker();
                case TWOGATE:
                    return buildTiles.getMainChokeBunker();
                case FOURPOOL:
                    if (buildTiles.getCloseBunkerTile() == null) {
                        return null;
                    }

                    return buildTiles.getCloseBunkerTile();
                case CCFIRST:
                case NEXUSFIRST:
                    if (gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.CCFIRST) {
                        if (!proxyBunkerAbandoned && new Time(game.getFrameCount()).greaterThan(new Time(7, 0))) {
                            float armySupply = 0;
                            for (CombatUnits combatUnit : gameState.getCombatUnits()) {
                                if (combatUnit.getUnitType().isWorker() || combatUnit.getUnitType().isBuilding()) {
                                    continue;
                                }
                                armySupply += combatUnit.getUnitType().supplyRequired() / 2.0f;
                            }

                            float enemyArmySupply = 0;
                            for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                                if (enemyUnit.getEnemyType().isWorker() || enemyUnit.getEnemyType().isBuilding()) {
                                    continue;
                                }
                                enemyArmySupply += enemyUnit.getEnemyType().supplyRequired() / 2.0f;
                            }

                            if (armySupply < enemyArmySupply) {
                                proxyBunkerAbandoned = true;
                            }
                        }

                        if (proxyBunkerAbandoned) {
                            return buildTiles.getNaturalChokeBunker();
                        }

                        for (Unit building : allBuildings) {
                            if (building.getType() == UnitType.Terran_Bunker
                                    && !mapInfo.getBaseTiles().contains(building.getTilePosition())
                                    && !mapInfo.getNaturalTiles().contains(building.getTilePosition())) {
                                return buildTiles.getNaturalChokeBunker();
                            }
                        }
                    }
                    else if (new Time(game.getFrameCount()).greaterThan(new Time(4, 0))
                            || (gameState.getSelectedPivot() != null && !gameState.getSelectedPivot().isRushActive())) {
                        return buildTiles.getNaturalChokeBunker();
                    }

                    Base rushTarget = mapInfo.getEnemyRushTargetBase(gameState.getKnownEnemyUnits());
                    if (rushTarget == null) {
                        break;
                    }
                    buildTiles.generateProxyBunkerTile(rushTarget);
                    return buildTiles.getProxyBunkerTile();
            }
        }

        if (bunkerPosition != null) {
            return bunkerPosition;
        }

        return null;
    }

    private TilePosition currentBunkerTile() {
        for (Unit building : allBuildings) {
            if (building.getType() == UnitType.Terran_Bunker) {
                return building.getTilePosition();
            }
        }

        for (PlannedItem pi : productionQueue) {
            if (pi.getUnitType() == UnitType.Terran_Bunker && pi.getBuildPosition() != null) {
                return pi.getBuildPosition();
            }
        }

        return setBunkerPosition();
    }

    private void relocateBuilding(PlannedItem pi, TilePosition correctPosition) {
        if (correctPosition == null || pi.getBuildPosition() == null || correctPosition.equals(pi.getBuildPosition())) {
            return;
        }

        if (pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
            pi.setBuildPosition(correctPosition);
            pi.setOpenerResponseItem(true);
            return;
        }

        if (pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED) {
            Workers builder = pi.getAssignedBuilder();

            if (builder != null) {
                builder.buildReset(pi, gameState.getResourceTracking());
                pi.setAssignedBuilder(null);
            }

            pi.setBuildPosition(correctPosition);
            pi.setOpenerResponseItem(true);
            return;
        }

        if (pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS) {
            if (pi.getBuildPosition().equals(buildTiles.getCloseBunkerTile())) {
                return;
            }

            for (Unit building : allBuildings) {
                if (building.getType() == pi.getUnitType() && building.getTilePosition().equals(pi.getBuildPosition()) && !building.isCompleted()) {
                    building.cancelConstruction();
                    break;
                }
            }

            Workers builder = pi.getAssignedBuilder();

            if (builder != null && builder.getUnit().exists()) {
                builder.setWorkerStatus(WorkerStatus.IDLE);
                builder.setBuildingPosition(null);
            }

            pi.setAssignedBuilder(null);
            pi.setBuildPosition(correctPosition);
            pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
            pi.setOpenerResponseItem(true);
        }
    }

    private void openerResponse() {
        appliedOpener = gameState.getEnemyOpener();

        for (PlannedItem pi : new ArrayList<>(productionQueue)) {
            if (pi.getPlannedItemType() != PlannedItemType.BUILDING || pi.getUnitType() != UnitType.Terran_Bunker) {
                continue;
            }

            if (buildTiles.isSecondBunkerTile(pi.getBuildPosition())) {
                continue;
            }

            relocateBuilding(pi, setBunkerPosition());
        }

        Map<UnitType, Integer> buildingCounts = new HashMap<>();
        for (UnitType building : gameState.getEnemyOpener().getBuildingResponse()) {
            if (building.isBuilding()) {
                buildingCounts.merge(building, 1, Integer::sum);
            }
        }

        if (gameState.getStartingOpener().buildType() == BuildType.MECH) {
            boolean factoryActiveOrComplete = unitTypeCount.get(UnitType.Terran_Factory) > 0 ||
                productionQueue.stream().anyMatch(pi -> pi.getUnitType() == UnitType.Terran_Factory &&
                    (pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED ||
                     pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS));

            productionQueue.removeIf(pi -> pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED &&
                (pi.getUnitType() != null && pi.getUnitType().isBuilding()) &&
                buildingCounts.containsKey(pi.getUnitType()) &&
                pi.getUnitType() != UnitType.Terran_Factory);

            if (!factoryActiveOrComplete && buildingCounts.containsKey(UnitType.Terran_Factory)) {
                productionQueue.stream()
                    .filter(pi -> pi.getUnitType() == UnitType.Terran_Factory &&
                        pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED)
                    .min(Comparator.comparingInt(PlannedItem::getSupply))
                    .ifPresent(productionQueue::remove);
            }

            for (UnitType deferredBuilding : gameState.getEnemyOpener().deferredBuildings()) {
                for (PlannedItem pi : productionQueue) {
                    if (pi.getUnitType() != deferredBuilding || pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS || pi.getPlannedItemStatus() == PlannedItemStatus.COMPLETE) {
                        continue;
                    }

                    if (pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED && pi.getAssignedBuilder() != null) {
                        pi.getAssignedBuilder().buildReset(pi, gameState.getResourceTracking());
                        pi.setAssignedBuilder(null);
                    }

                    deferredPriorities.putIfAbsent(pi, pi.getPriority());
                    pi.setPriority(2);
                }
            }
        }
        else {
            productionQueue.removeIf(pi -> pi.getUnitType() != null && pi.getUnitType().isBuilding() && buildingCounts.containsKey(pi.getUnitType()) && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED); }

        for (UnitType buildingType : gameState.getEnemyOpener().removeBuildings()) {
            List<PlannedItem> queueSnapshot = new ArrayList<>(productionQueue);
            Optional<PlannedItem> toRemove = queueSnapshot.stream()
                    .filter(pi -> pi.getUnitType() == buildingType
                            && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED)
                    .max(Comparator.comparingInt(PlannedItem::getSupply));

            toRemove.ifPresent(productionQueue::remove);
        }

        if (supplyDelayedOpeners.add(gameState.getEnemyOpener().getStrategyName())) {
            HashMap<UnitType, Integer> supplyDelays = gameState.getEnemyOpener().supplyDelays();

            for (UnitType delayedType : supplyDelays.keySet()) {
                int supplyDelay = supplyDelays.get(delayedType);

                for (PlannedItem pi : new ArrayList<>(productionQueue)) {
                    if (pi.getUnitType() != delayedType || pi.getPlannedItemStatus() != PlannedItemStatus.NOT_STARTED) {
                        continue;
                    }

                    if (pi.getSupply() == null || pi.getSupply() == 0) {
                        continue;
                    }

                    productionQueue.remove(pi);
                    pi.setSupply(pi.getSupply() + supplyDelay);
                    productionQueue.add(pi);
                }
            }
        }

        HashSet<PlannedItem> preResponseItems = new HashSet<>(productionQueue);

        for (UnitType building : gameState.getEnemyOpener().getBuildingResponse()) {
            boolean alreadyInProgress = productionQueue.stream().anyMatch(pi -> pi.getUnitType() == building && pi.getPlannedItemStatus() != PlannedItemStatus.NOT_STARTED);

            if ((unitTypeCount.get(building) == 0 || building == UnitType.Terran_Command_Center) && !alreadyInProgress && building.isBuilding()) {
                if (building.isAddon()) {
                    addToQueue(building, PlannedItemType.ADDON, 1);
                }
                else {
                    if (building == UnitType.Terran_Missile_Turret) {
                        TilePosition bunkerTile = currentBunkerTile();

                        if (gameState.getEnemyOpener().mineralLineTurretsOnly()) {
                            LinkedHashSet<Base> turretBases = new LinkedHashSet<>();
                            turretBases.add(mapInfo.getStartingBase());
                            turretBases.add(mapInfo.getNaturalBase());
                            turretBases.addAll(mapInfo.getOwnedBases());

                            for (Base base : turretBases) {
                                TilePosition turretTile = buildTiles.getMineralLineTurrets().get(base);
                                if (turretTile != null && !hasTurretAtBase(turretTile) && !hasPositionInQueue(turretTile) && !tileTaken(turretTile)) {
                                    addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, turretTile, 1);
                                    break;
                                }
                            }
                        }
                        else if ((mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural() || (bunkerTile != null && mapInfo.getNaturalTiles().contains(bunkerTile))) && buildTiles.getNaturalChokeTurret() != null
                                && !reservedTurretPositions.contains(buildTiles.getNaturalChokeTurret())) {
                            reservedTurretPositions.add(buildTiles.getNaturalChokeTurret());
                            addToQueue(building, PlannedItemType.BUILDING, buildTiles.getNaturalChokeTurret(),1);
                        }
                        else if (buildTiles.getMainChokeTurret() != null && !hasTurretAtBase(buildTiles.getMainChokeTurret()) && !hasPositionInQueue(buildTiles.getMainChokeTurret())) {
                            reservedTurretPositions.add(buildTiles.getMainChokeTurret());
                            addToQueue(building, PlannedItemType.BUILDING, buildTiles.getMainChokeTurret(),1);
                        }
                        else {
                            for (TilePosition turretTile : gameState.getBuildTiles().getMainTurrets()) {
                                if (turretTile != null && !hasTurretAtBase(turretTile) && !hasPositionInQueue(turretTile) && !tileTaken(turretTile)) {
                                    addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, turretTile, 3);
                                    break;
                                }
                            }
                        }

                    }
                    else if (building == UnitType.Terran_Bunker) {
                        addToQueue(building, PlannedItemType.BUILDING, 0);
                    }
                    else {
                        if (building.canBuildAddon()) {
                            addToQueue(building, PlannedItemType.BUILDING, 1, true);
                        }
                        else {
                            addToQueue(building, PlannedItemType.BUILDING, 1);
                        }
                    }
                }
            }
            // TODO: add separate list for units
            else if (!building.isBuilding()) {
                addToQueue(building, PlannedItemType.UNIT, 1);
            }
        }

        if (!gameState.getEnemyOpener().additionalBuildings().isEmpty()) {
            for (UnitType building : gameState.getEnemyOpener().additionalBuildings()) {
                if (building.canProduce()) {
                    addToQueue(building, PlannedItemType.BUILDING, 1);
                }
                else {
                    addToQueue(building, 20, PlannedItemType.BUILDING, 2);
                }

            }
        }

        if (!gameState.getEnemyOpener().getUnitResponse().isEmpty()) {
            productionQueue.removeIf(pi -> gameState.getEnemyOpener().getUnitResponse().contains(pi.getUnitType()));
        }

        for (UpgradeType upgrade : gameState.getEnemyOpener().getUpgradeResponse()) {
            UnitType upgradeBuilding = upgrade.whatUpgrades();
            if (gameState.getStartingOpener().buildType() == BuildType.MECH
                    && (upgradeBuilding == UnitType.Terran_Engineering_Bay || upgradeBuilding == UnitType.Terran_Academy)) {
                continue;
            }

            boolean existingUpgrade = false;
            PlannedItem existingItem = null;
            UnitType researchBuilding = null;
            int upgradeLevel = 1;

            for (PlannedItem pi : productionQueue) {
                if (pi.getUpgradeType() != null && upgrade != null) {
                    if (pi.getUpgradeType() == upgrade) {
                        researchBuilding = pi.getTechBuilding();
                        upgradeLevel = pi.getUpgradeLevel();
                        existingItem = pi;
                        existingUpgrade = true;
                        break;
                    }
                }
            }

            if (existingUpgrade) {
                if (existingItem.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                    productionQueue.removeIf(pi -> pi.getUpgradeType() != null && pi.getUpgradeType() == upgrade);
                    productionQueue.add(new PlannedItem(upgrade, 0, PlannedItemType.UPGRADE,  researchBuilding, upgradeLevel,1));
                }
            }
            else {
                if (game.self().getUpgradeLevel(upgrade) < upgradeLevel) {
                    productionQueue.add(new PlannedItem(upgrade, 0, PlannedItemType.UPGRADE, researchBuilding, upgradeLevel,1));
                }
            }
        }

        for (TechType tech : gameState.getEnemyOpener().getTechUpgradeResponse()) {
            boolean existingUpgrade = false;
            PlannedItem existingItem = null;

            for (PlannedItem pi : productionQueue) {
                if (pi.getTechUpgrade() != null && tech != null) {
                    if (pi.getTechUpgrade() == tech) {
                        existingItem = pi;
                        existingUpgrade = true;
                        break;
                    }
                }
            }

            if (existingUpgrade) {
                if (existingItem.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                    productionQueue.removeIf(pi -> pi.getTechUpgrade() != null && pi.getTechUpgrade() == tech);
                    productionQueue.add(new PlannedItem(tech, 0, PlannedItemType.UPGRADE, UnitType.Terran_Machine_Shop, 1));
                }
            }
            else {
                if (!game.self().hasResearched(tech)) {
                    productionQueue.add(new PlannedItem(tech, 0, PlannedItemType.UPGRADE, UnitType.Terran_Machine_Shop, 1));
                }
            }
        }

        for (PlannedItem pi : productionQueue) {
            if (preResponseItems.contains(pi)) {
                continue;
            }

            pi.setOpenerResponseItem(true);
        }
    }

    private void enemyTechUnitResponse() {
        if (gameState.getKnownEnemyTechUnits().isEmpty()) {
            return;
        }

        for (EnemyTechUnits techUnit : gameState.getKnownEnemyTechUnits()) {
            if (techUnit instanceof SiegeTank
                    && gameState.getEnemyRace() == Race.Terran
                    && new Time(game.getFrameCount()).lessThanOrEqual(new Time(8, 0))
                    && new Time(techUnit.getFirstDetectedFrame()).greaterThan(new Time(6, 0))) {
                continue;
            }

            int responsePriority = 1;
            if (techUnit instanceof SiegeTank) {
                responsePriority = 2;
            }
            int finalResponsePriority = responsePriority;

            if (techUnit.getFriendlyBuildingResponse().isEmpty()) {
                continue;
            }

            //Remove buildings already owned and already highest priority in queue
            techUnit.getFriendlyBuildingResponse().removeIf(
                    buildingResponse -> allBuildings.stream().anyMatch(unit -> unit.getType() == buildingResponse));

            techUnit.getFriendlyBuildingResponse().removeIf(buildingPriority ->
                    productionQueue.stream().anyMatch(pi -> pi.getUnitType() == buildingPriority
                            && ((pi.getPriority() <= finalResponsePriority && pi.getSupply() == 0) || pi.getPlannedItemStatus() != PlannedItemStatus.NOT_STARTED)));

            for (UnitType buildingResponse : techUnit.getFriendlyBuildingResponse()) {
                productionQueue.removeIf(pi -> pi.getUnitType() == buildingResponse
                        && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED
                        && (pi.getPriority() > finalResponsePriority || pi.getSupply() > 0));

                if (buildingResponse.isAddon()) {
                    addToQueue(buildingResponse, PlannedItemType.ADDON, finalResponsePriority);
                }
                else {
                    if (buildingResponse.canBuildAddon()) {
                        addToQueue(buildingResponse, PlannedItemType.BUILDING, finalResponsePriority, true);
                    }
                    else {
                        addToQueue(buildingResponse, PlannedItemType.BUILDING, finalResponsePriority);
                    }
                }


            }

            //Spam turrets if flyers are detected
            if (techUnit.isFlyer()) {
                for (Base base : mapInfo.getOwnedBases()) {
                    TilePosition turretTile = buildTiles.getMineralLineTurrets().get(base);
                    if (turretTile != null && !hasTurretAtBase(turretTile) && !hasPositionInQueue(turretTile) && !tileTaken(turretTile)) {
                        addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, turretTile,2);
                    }
                }

                if (!techUnit.mineralLineTurretsOnly()) {
                    int mainTurretsBuilt = (int) buildTiles.getMainTurrets().stream().filter(t -> hasTurretAtBase(t)).count();
                    int mainTurretsInQueue = (int) buildTiles.getMainTurrets().stream().filter(t -> hasPositionInQueue(t)).count();
                    int mainTurretsToAdd = buildTiles.getMainTurrets().size() - mainTurretsBuilt - mainTurretsInQueue;
                    int mainTurretsAdded = 0;

                    for (TilePosition turretTile : buildTiles.getMainTurrets()) {
                        if (mainTurretsAdded >= mainTurretsToAdd) {
                            break;
                        }

                        if (turretTile != null && !hasTurretAtBase(turretTile) && !hasPositionInQueue(turretTile)
                                && !tileTaken(turretTile)) {
                            addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, turretTile, 3);
                            mainTurretsAdded++;
                        }
                    }

                    TilePosition mainChokeTurret = buildTiles.getMainChokeTurret();
                    TilePosition naturalChokeTurret = buildTiles.getNaturalChokeTurret();

                    if (mainChokeTurret != null && !hasTurretAtBase(mainChokeTurret) && !hasPositionInQueue(mainChokeTurret) && !tileTaken(mainChokeTurret)) {
                        addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, mainChokeTurret, 2);
                    }

                    if (naturalChokeTurret != null && !hasTurretAtBase(naturalChokeTurret)
                            && !hasPositionInQueue(naturalChokeTurret) && !tileTaken(naturalChokeTurret)
                            && mapInfo.isNaturalOwned() && !gameState.isEnemyInNatural()) {
                        addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, naturalChokeTurret, 2);
                    }
                }
            }

            if (techUnit.getFriendlyUpgradeResponse().isEmpty()) {
                continue;
            }

            for (PlannedItem upgradeResponse : techUnit.getFriendlyUpgradeResponse()) {
                boolean existingUpgrade = false;
                PlannedItem overlappingUpgrade = null;

                for (PlannedItem pi : productionQueue) {
                    if (pi.getTechUpgrade() != null && upgradeResponse.getTechUpgrade() != null) {
                        if (pi.getTechUpgrade() == upgradeResponse.getTechUpgrade()) {
                            overlappingUpgrade = pi;
                            break;
                        }
                    }

                    if (pi.getUpgradeType() != null && upgradeResponse.getUpgradeType() != null) {
                        if (pi.getUpgradeType() == upgradeResponse.getUpgradeType()) {
                            overlappingUpgrade = pi;
                            break;
                        }
                    }
                }

                if (overlappingUpgrade != null) {
                    if (upgradeResponse.getSupply() < overlappingUpgrade.getSupply()
                            && overlappingUpgrade.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED) {
                        productionQueue.remove(overlappingUpgrade);
                    }
                    else {
                        existingUpgrade = true;
                    }
                }

                if (upgradeResponse.getTechUpgrade() != null) {
                    if (game.self().hasResearched(upgradeResponse.getTechUpgrade())) {
                        existingUpgrade = true;
                    }
                }

                if (upgradeResponse.getUpgradeType() != null) {
                    if (game.self().getUpgradeLevel(upgradeResponse.getUpgradeType()) >= upgradeResponse.getUpgradeLevel()) {
                        existingUpgrade = true;
                    }
                }

                if (!existingUpgrade) {
                    productionQueue.add(upgradeResponse);
                }
            }

        }
    }

    private void enemyTechBuildingResponse() {
        if (gameState.getKnownEnemyTechBuildings().isEmpty()) {
            return;
        }

        for (EnemyTechBuilding techBuilding : gameState.getKnownEnemyTechBuildings()) {
            if (!techBuilding.getFriendlyBuildingResponse().isEmpty()) {
                techBuilding.getFriendlyBuildingResponse().removeIf(buildingResponse ->
                        allBuildings.stream().anyMatch(unit -> unit.getType() == buildingResponse));

                techBuilding.getFriendlyBuildingResponse().removeIf(buildingPriority ->
                        productionQueue.stream().anyMatch(pi -> pi.getUnitType() == buildingPriority
                        && ((pi.getPriority() <= 1 && pi.getSupply() == 0) || pi.getPlannedItemStatus() != PlannedItemStatus.NOT_STARTED)));

                for (UnitType buildingResponse : techBuilding.getFriendlyBuildingResponse()) {
                    productionQueue.stream()
                            .filter(pi -> pi.getUnitType() == buildingResponse
                                    && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED
                                    && (pi.getPriority() > 1 || pi.getSupply() > 0))
                            .min(Comparator.comparingInt(PlannedItem::getSupply))
                            .ifPresent(productionQueue::remove);

                    if (buildingResponse.isAddon()) {
                        addToQueue(buildingResponse, PlannedItemType.ADDON, 1);
                    }
                    else {
                        if (buildingResponse.canBuildAddon()) {
                            addToQueue(buildingResponse, PlannedItemType.BUILDING, 1, true);
                        }
                        else {
                            addToQueue(buildingResponse, PlannedItemType.BUILDING, 1);
                        }
                    }
                }
            }

            if (techBuilding.getFriendlyUpgradeResponse().isEmpty()) {
                continue;
            }

            for (PlannedItem upgradeResponse : techBuilding.getFriendlyUpgradeResponse()) {
                boolean existingUpgrade = false;

                for (PlannedItem pi : productionQueue) {
                    if (pi.getTechUpgrade() != null && upgradeResponse.getTechUpgrade() != null) {
                        if (pi.getTechUpgrade() == upgradeResponse.getTechUpgrade()) {
                            existingUpgrade = true;
                            break;
                        }
                    }

                    if (pi.getUpgradeType() != null && upgradeResponse.getUpgradeType() != null) {
                        if (pi.getUpgradeType() == upgradeResponse.getUpgradeType()) {
                            existingUpgrade = true;
                            break;
                        }
                    }
                }

                if (upgradeResponse.getTechUpgrade() != null) {
                    if (game.self().hasResearched(upgradeResponse.getTechUpgrade())) {
                        existingUpgrade = true;
                    }
                }

                if (upgradeResponse.getUpgradeType() != null) {
                    if (game.self().getUpgradeLevel(upgradeResponse.getUpgradeType()) >= upgradeResponse.getUpgradeLevel()) {
                        existingUpgrade = true;
                    }
                }

                if (!existingUpgrade) {
                    productionQueue.add(upgradeResponse);
                }
            }
        }

    }

    private boolean hasTurretAtBase(TilePosition location) {
        for (Unit unit : game.self().getUnits()) {
            if (unit.getType() == UnitType.Terran_Missile_Turret &&
                    unit.getTilePosition().equals(location)) {
                return true;
            }
        }
        return false;
    }

    //Track number of buildings to check for building requirements
    private void addUnitTypeCount(Unit unit) {
        unitTypeCount.put(unit.getType(), unitTypeCount.get(unit.getType()) + 1);
    }

    private void initUnitCounts()  {
        for (UnitType unitType : UnitType.values()) {
            if (unitType.getRace().toString().equals("Terran") && !unitType.isCritter() && !unitType.isHero() && !unitType.isBeacon() && !unitType.isSpecialBuilding()) {
                unitTypeCount.put(unitType, 0);
            }
        }
    }

    private boolean isUpgrading(UpgradeType upgradeType) {
        for (Unit researchBuilding : allBuildings) {
            if (researchBuilding.getAddon() != null && researchBuilding.getAddon().getUpgrade() == upgradeType) {
                return true;
            }

            if (researchBuilding.getUpgrade() == upgradeType) {
                return true;
            }
        }
        return false;
    }

    private boolean researchBuildingAvailable(TechType techType) {
        for (Unit researchBuilding : allBuildings) {
            if (researchBuilding.getAddon() != null && researchBuilding.getAddon().getTech() == techType) {
                return true;
            }

            if (researchBuilding.getTech() == techType) {
                return true;
            }
        }
        return false;
    }

    private void researchUpgrade(UpgradeType upgradeType) {
        if (gameState.getResourceTracking().getAvailableMinerals() >= upgradeType.mineralPrice() && gameState.getResourceTracking().getAvailableGas() >= upgradeType.gasPrice()) {
            for (Unit researchBuilding : allBuildings) {
                if (researchBuilding.canUpgrade(upgradeType) && !researchBuilding.isUpgrading()) {
                    researchBuilding.upgrade(upgradeType);
                    break;
                }
            }
        }
    }

    private void researchTech(TechType techType) {
        if (gameState.getResourceTracking().getAvailableMinerals() >= techType.mineralPrice() && gameState.getResourceTracking().getAvailableGas() >= techType.gasPrice()) {
            for (Unit researchBuilding : allBuildings) {
                if (researchBuilding.canResearch(techType) && !researchBuilding.isUpgrading()) {
                    researchBuilding.research(techType);
                    break;
                }
            }
        }

    }

    private boolean canUpgrade(UpgradeType upgradeType) {
        for (Unit researchBuilding : allBuildings) {
            if (researchBuilding.canUpgrade(upgradeType) && !researchBuilding.isUpgrading() && !researchBuilding.isResearching()) {
                return true;
            }
        }
        return false;
    }

    private boolean researchBuildingAvailable(UnitType unitType) {
        int availableBuildings = 0;
        for (Unit researchBuilding : allBuildings) {
            if (researchBuilding.getType() == unitType && researchBuilding.isCompleted() && !(researchBuilding.isResearching() || researchBuilding.isUpgrading())) {
                availableBuildings++;
            }
        }
        return availableBuildings > 0;
    }

    private boolean buildingInProduction(TilePosition tilePosition, UnitType unitType) {
        if (tilePosition == null) {
            return false;
        }

        for (Unit building : allBuildings) {
            if (building.getType() == unitType && building.getTilePosition().getX() == tilePosition.getX() && building.getTilePosition().getY() == tilePosition.getY()) {
                return true;
            }
        }
        return false;
    }

    private void resetUnitInProduction(Unit destroyedBuilding) {
        for (PlannedItem pi : productionQueue) {
            if (pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS && pi.getPlannedItemType() == PlannedItemType.UNIT && pi.getProductionBuilding() == destroyedBuilding) {
                pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                pi.setProductionBuilding(null);
            }
        }
    }

    private void removeUnitTypeCount(Unit unit) {
            unitTypeCount.put(unit.getType(), unitTypeCount.get(unit.getType()) - 1);
    }

    private void removeUnitTypeCount(UnitType unit) {
        unitTypeCount.put(unit, unitTypeCount.get(unit) - 1);
    }

    private void removeBuilding(Unit unit) {
        allBuildings.remove(unit);
        productionBuildings.remove(unit);
    }

    private void resetBuilding(Unit unit) {
        for (PlannedItem pi : productionQueue) {
            if (pi.getPlannedItemStatus() == PlannedItemStatus.IN_PROGRESS && pi.getUnitType() == unit.getType()) {
                for (Workers worker : gameState.getWorkers()) {
                    if (!worker.getUnit().exists()) {
                        continue;
                    }

                    if (worker.getUnit() == null || pi.getAssignedBuilder() == null) {
                        continue;
                    }

                    if (worker.getUnit().getID() == pi.getAssignedBuilder().getUnitID()) {
                        worker.setWorkerStatus(WorkerStatus.IDLE);
                        break;
                    }
                }
                pi.setPlannedItemStatus(PlannedItemStatus.NOT_STARTED);
                pi.setAssignedBuilder(null);
                pi.setBuildPosition(null);
                pi.setPriority(1);
                break;
            }
        }
    }

    private boolean meetsRequirements(UnitType unitType) {
        Map<UnitType, Integer> requiredUnits = unitType.requiredUnits();

        if (requiredUnits.isEmpty()) {
            return true;
        }

        if (requiredUnits.size() == 1 && requiredUnits.containsKey(UnitType.Terran_SCV)) {
            return true;
        }

        if (unitType.isBuilding()) {
            if (unitType.tileHeight() == 3 && unitType.tileWidth() == 4 && buildTiles.getLargeBuildTiles().isEmpty() && buildTiles.getLargeBuildTilesNoGap().isEmpty()) {
                return false;
            }
            if (unitType.tileHeight() == 2 && unitType.tileWidth() == 3 && buildTiles.getMediumBuildTiles().isEmpty()) {
                return false;
            }

            //Check if refinery exists so gas buildings don't deadlock build
            if (unitType.gasPrice() > 0 && unitTypeCount.get(UnitType.Terran_Refinery) == 0) {
                return false;
            }
        }

        if (unitType.gasPrice() > 0 && unitTypeCount.get(UnitType.Terran_Refinery) == 0) {
            return false;
        }

        for (Map.Entry<UnitType, Integer> requirement : requiredUnits.entrySet()) {
            UnitType requiredUnit = requirement.getKey();
            int requiredCount = requirement.getValue();

            if (!requiredUnit.isBuilding()) {
                continue;
            }

            if (unitTypeCount.get(requiredUnit) < requiredCount) {
                return false;
            }
        }

        return true;
    }

    private boolean tileTaken(TilePosition tilePosition) {
        for (PlannedItem pi : productionQueue) {
            if (pi.getBuildPosition() == null) {
                continue;
            }

            if (pi.getBuildPosition() == tilePosition) {
                return true;
            }
        }
        return false;
    }

    private void queueSecondBunker() {
        BuildPivot selectedPivot = gameState.getSelectedPivot();
        if (selectedPivot == null || !selectedPivot.buildsSecondBunker()) {
            return;
        }

        int bioCount = unitTypeCount.getOrDefault(UnitType.Terran_Marine, 0) + unitTypeCount.getOrDefault(UnitType.Terran_Firebat, 0);
        if (bioCount < 3) {
            return;
        }

        TilePosition secondBunkerTile = null;
        for (Unit building : allBuildings) {
            if (building.getType() != UnitType.Terran_Bunker || !building.isCompleted()) {
                continue;
            }

            TilePosition candidate = buildTiles.getSecondBunkerTile(building.getTilePosition());
            if (candidate == null) {
                continue;
            }

            if (secondBunkerTile == null || building.getTilePosition().equals(buildTiles.getNaturalChokeBunker())) {
                secondBunkerTile = candidate;
            }
        }

        if (secondBunkerTile == null || hasPositionInQueue(secondBunkerTile)) {
            return;
        }

        for (Unit building : allBuildings) {
            if (building.getType() == UnitType.Terran_Bunker && secondBunkerTile.equals(building.getTilePosition())) {
                return;
            }
        }

        addToQueue(UnitType.Terran_Bunker, PlannedItemType.BUILDING, secondBunkerTile, 3);
    }

    private boolean canBeResearched(UnitType unitType) {
        if (unitType == null) {
            return false;
        }

        return unitTypeCount.get(unitType) > 0;
    }

    private boolean hasPositionInQueue(TilePosition tilePosition) {
        return productionQueue.stream().anyMatch(pi -> pi.getBuildPosition() != null && pi.getBuildPosition().equals(tilePosition) && pi.getPlannedItemStatus() != PlannedItemStatus.COMPLETE);
    }

    private boolean ccOnLocation(PlannedItem pi) {
        Unit commandCenter = pi.getAddOnParent();

        for (Base base : mapInfo.getOwnedBases()) {
            if (commandCenter.getDistance(base.getCenter()) < 30) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPendingSupplyZeroUnit() {
        for (PlannedItem pi : productionQueue) {
            if (pi.getPlannedItemType() == PlannedItemType.UNIT
                    && pi.getPriority() <= 1
                    && pi.getSupply() == 0
                    && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED
                    && meetsRequirements(pi.getUnitType())) {
                return true;
            }
        }
        return false;
    }

    public void onFrame() {
        scvProduction();
        unitProduction.onFrame();
        production();
        addSupplyDepot();
        addExpansion();
        queueSecondBunker();

        if (gameState.getEnemyOpener() != null && gameState.getEnemyOpener() != appliedOpener) {
            openerResponse();
        }

        enemyTechUnitResponse();
        enemyTechBuildingResponse();
        buildTiles.onFrame();
        expansionCriteria.onFrame();
    }

    public void onUnitCreate(Unit unit) {
        if (unit.getType().isBuilding()) {
            allBuildings.add(unit);
        }

        if (unit.getType() == UnitType.Terran_Command_Center) {
            addCCTurret(unit);
            addToQueue(UnitType.Terran_Comsat_Station, PlannedItemType.ADDON, 2);

            if (mapInfo.getNaturalBase().getLocation().getDistance(unit.getTilePosition()) < 10
                    && !unit.getTilePosition().equals(buildTiles.getMainBaseCCTile())
                    && !mapInfo.hasBunkerInNatural()
                    && (gameState.getStartingOpener().buildType() == BuildType.BIO || gameState.getEnemyOpener() != null)) {
                addToQueue(UnitType.Terran_Bunker, PlannedItemType.BUILDING, buildTiles.getNaturalChokeBunker(), 3);
            }
        }
    }

    public void onUnitComplete(Unit unit) {
        addUnitTypeCount(unit);

        if (unit.getType() == UnitType.Terran_Bunker && !deferredPriorities.isEmpty()) {
            for (Map.Entry<PlannedItem, Integer> deferred : deferredPriorities.entrySet()) {
                deferred.getKey().setPriority(deferred.getValue());
            }
            deferredPriorities.clear();
        }

        if (unit.getType() == UnitType.Terran_Command_Center
                && productionQueue.stream()
                .noneMatch(pi -> pi.getUnitType() == UnitType.Terran_Refinery
                        && pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED)) {
            addToQueue(UnitType.Terran_Refinery, PlannedItemType.BUILDING, 3);
        }

        if (unit.canTrain() || unit.getType() == UnitType.Terran_Science_Facility) {
            productionBuildings.add(unit);
        }
        buildTiles.onUnitComplete(unit);
    }

    public void onUnitDestroy(Unit unit) {
        if (unit.isCompleted()) {
            removeUnitTypeCount(unit);
        }

        removeBuilding(unit);

        if (unit.getType().isBuilding()) {
            if (unit.getType() != UnitType.Terran_Bunker && unit.getType() != UnitType.Terran_Missile_Turret && unit.getPosition() != null) {
                int destroyedFrame = game.getFrameCount();
                int windowFrames = new Time(1, 0).getFrames();
                Position destroyedCenter = unit.getPosition();
                destroyedBuildingFrames.values().removeIf(previousFrame -> destroyedFrame - previousFrame >= windowFrames);

                for (Position previousCenter : destroyedBuildingFrames.keySet()) {
                    if (previousCenter.getDistance(destroyedCenter) <= 96) {
                        excludedBuildZones.add(destroyedCenter);
                        break;
                    }
                }

                destroyedBuildingFrames.put(destroyedCenter, destroyedFrame);
            }

            if (unit.getType() == UnitType.Terran_Refinery) {
                return;
            }

            if (unit.getType() == UnitType.Terran_Bunker
                    && !mapInfo.getBaseTiles().contains(unit.getTilePosition())
                    && !mapInfo.getNaturalTiles().contains(unit.getTilePosition())) {
                proxyBunkerAbandoned = true;
            }

            if (unit.getType() == UnitType.Terran_Bunker && unit.isCompleted()) {
                for (Unit building : allBuildings) {
                    if (building.getType() == UnitType.Terran_Bunker && buildTiles.isBunkerPair(unit.getTilePosition(), building.getTilePosition())) {
                        return;
                    }
                }
            }

            if (unit.getType() == UnitType.Terran_Bunker && gameState.getCurrentBuildType() != BuildType.BIO) {
                boolean bunkerAlreadyQueued = productionQueue.stream().anyMatch(pi -> pi.getUnitType() == UnitType.Terran_Bunker
                        && (pi.getPlannedItemStatus() == PlannedItemStatus.NOT_STARTED || pi.getPlannedItemStatus() == PlannedItemStatus.SCV_ASSIGNED));

                if (!bunkerAlreadyQueued && gameState.getEnemyOpener() != null && gameState.getEnemyOpener().getBuildingResponse().contains(UnitType.Terran_Bunker)) {
                    addToQueue(unit.getType(), PlannedItemType.BUILDING, 1);
                }
                return;
            }

            if (unit.getType() == UnitType.Terran_Missile_Turret) {
                reservedTurretPositions.remove(unit.getTilePosition());
                addToQueue(UnitType.Terran_Missile_Turret, PlannedItemType.BUILDING, unit.getTilePosition(), 3);

                if (!unit.isCompleted()) {
                    resetBuilding(unit);
                }

                return;
            }

            //Readd everything as P1 except CCs after the natural
            if (!unit.isCompleted()) {
                resetBuilding(unit);
            }
            else if (unit.getType().isAddon()){
                addToQueue(unit.getType(), PlannedItemType.ADDON, 2);
            }
            else if (unit.getType() == UnitType.Terran_Command_Center && mapInfo.isNaturalOwned()) {
                addToQueue(unit.getType(), PlannedItemType.BUILDING, 4);
            }
            else {
                if (mapInfo.getBaseTiles().contains(unit.getTilePosition())) {
                    addToQueue(unit.getType(), PlannedItemType.BUILDING, 1);
                }
                else if (unit.getTilePosition() != unit.getInitialTilePosition()) {
                    addToQueue(unit.getType(), PlannedItemType.BUILDING, 2);
                }
                else {
                    addToQueue(unit.getType(), PlannedItemType.BUILDING, 5);
                }
            }

            resetUnitInProduction(unit);

            if (unit.getType().tileHeight() == 3 && unit.getType().tileWidth() == 4) {
                if (unit.getType() == UnitType.Terran_Command_Center) {
                    mapInfo.readdExpansion(unit);
                    return;
                }

                if (unit.getTilePosition() != unit.getInitialTilePosition()) {
                    buildTiles.getLargeBuildTiles().add(unit.getInitialTilePosition());
                    return;
                }

                buildTiles.getLargeBuildTiles().add(unit.getTilePosition());
            }
            else if (unit.getType().tileHeight() == 2 && unit.getType().tileWidth() == 3) {
                if (unit.getType() == UnitType.Terran_Bunker) {
                    return;
                }

                buildTiles.getMediumBuildTiles().add(unit.getTilePosition());
            }
        }

    }

    public void onUnitMorph(Unit unit) {
        if (unit.getType().isBuilding()) {
            allBuildings.add(unit);
        }

        if (unit.getType() == UnitType.Terran_Siege_Tank_Siege_Mode) {
            removeUnitTypeCount(UnitType.Terran_Siege_Tank_Tank_Mode);
        }
        else if (unit.getType() == UnitType.Terran_Siege_Tank_Tank_Mode) {
            removeUnitTypeCount(UnitType.Terran_Siege_Tank_Siege_Mode);
        }
    }

}