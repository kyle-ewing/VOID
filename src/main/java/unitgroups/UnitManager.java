package unitgroups;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;

import bwapi.Game;
import bwapi.Position;
import bwapi.Race;
import bwapi.TechType;
import bwapi.TilePosition;
import bwapi.Unit;
import bwapi.UnitType;
import bwapi.UpgradeType;
import information.GameState;
import information.MapInfo;
import information.Scouting;
import information.enemy.EnemyInformation;
import information.enemy.EnemyUnits;
import information.enemy.enemyopeners.EnemyStrategy;
import information.enemy.enemyopeners.EnemyStrategyName;
import information.enemy.enemytechunits.EnemyTechUnits;
import macro.buildorders.BuildType;
import macro.buildpivots.BuildPivot;
import map.PathFinding;
import map.bwemwrappers.Area;
import map.bwemwrappers.Base;
import map.bwemwrappers.ChokePoint;
import planner.PlannedItem;
import planner.PlannedItemStatus;
import planner.PlannedItemType;
import unitgroups.squads.Squad;
import unitgroups.squads.SquadManager;
import unitgroups.units.Building;
import unitgroups.units.CombatUnitCreator;
import unitgroups.units.CombatUnits;
import unitgroups.units.SiegeTank;
import unitgroups.units.UnitStatus;
import unitgroups.units.Vulture;
import unitgroups.units.WorkerStatus;
import unitgroups.units.Workers;
import util.ClosestUnit;
import util.RallyPoint;
import util.Time;

public class UnitManager {

    private EnemyInformation enemyInformation;
    private MapInfo mapInfo;
    private Game game;
    private GameState gameState;
    private SquadManager squadManager;
    private CombatUnitCreator combatUnitCreator;
    private Scouting scouting;
    private RallyPoint rallyPoint;
    private PathFinding pathFinding;
    private HashSet<CombatUnits> combatUnits;
    private HashMap<Base, CombatUnits> claimedVultureBases = new HashMap<>();
    private HashMap<UnitType, Integer> unitCount;
    private HashMap<Base, CombatUnits> designatedScouts = new HashMap<>();
    private EnemyUnits priorityTarget = null;
    private int bunkerLoad = 0;
    private int scouts = 0;
    private int rallyClock = 0;
    private int lastScanFrame = -1;
    private Unit bunker = null;
    private Unit secondBunker = null;
    private boolean beingAllInned = false;
    private boolean defendedEnemyOpener = false;
    private boolean pivotRushCompleted = false;
    private boolean rushUnloadActive = false;
    private Unit naturalBaseCC = null;
    private boolean naturalRallySieged = false;
    private int raidLaunchFrame = -1;
    private boolean raidRecalled = false;

    public UnitManager(EnemyInformation enemyInformation, GameState gameState, MapInfo mapInfo, Game game, Scouting scouting) {
        this.enemyInformation = enemyInformation;
        this.gameState = gameState;
        this.mapInfo = mapInfo;
        this.game = game;
        this.scouting = scouting;
        this.squadManager = new SquadManager(game, gameState, enemyInformation);
        this.combatUnitCreator = new CombatUnitCreator(game, enemyInformation);
        this.pathFinding = mapInfo.getPathFinding();
        this.rallyPoint = new RallyPoint(game, pathFinding, gameState, mapInfo);

        combatUnits = gameState.getCombatUnits();
        unitCount = gameState.getUnitTypeCount();
    }

    public RallyPoint getRallyPoint() {
        return rallyPoint;
    }

    public void onFrame() {
        int frameCount = game.getFrameCount();
        enemyOpenerResponse();
        rallyPoint.onFrame();
        squadManager.onFrame();

        if (gameState.getEnemyOpener() != null && !defendedEnemyOpener) {
            rallyClock++;
        }

        if (new Time(rallyClock).greaterThan(new Time(4, 0))) {
            if (!gameState.isEnemyInBase() && !gameState.isEnemyInNatural()) {
                defendedEnemyOpener = true;
                rallyClock = 0;
            }
            else {
                rallyClock = 0;
            }
        }

        for (CombatUnits combatUnit : combatUnits) {
            combatUnit.microOnFrame();
        }

        if (frameCount % 8 != 0) {
            return;
        }

        flyNaturalBaseCC();
        endNaturalDepotPush();
        pivotRushRecall();
        recallBrokenAttack();
        recallAbortedRaid();
        latchRaidLaunch();
        refreshSiegedNaturalRally();
        Unit rushBunker = findRushBunker();

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitStatus() == UnitStatus.LIFTABLE  && !combatUnit.getUnit().isLifted()) {
                liftBuilding(combatUnit);
            }
            else if (combatUnit.getUnitStatus() == UnitStatus.LIFTABLE && combatUnit.getUnit().isLifted()) {
                landBuilding(combatUnit);
            }

            //Skip over units who don't move or need to be controlled
            if (combatUnit.hasStaticStatus()) {
                continue;
            }

            combatUnit.onFrame();
            combatUnit.setHasTankSupport(hasTankSupport(combatUnit));
            inRangeOfThreat(combatUnit);
            siegedTankThreat(combatUnit);

            //Set rally point if not set
            if (combatUnit.getRallyPoint() == null || (mapInfo.getNaturalBase() != null && !combatUnit.isNaturalRallySet())) {
                if (mapInfo.getOwnedBases().contains(mapInfo.getNaturalBase())) {
                    combatUnit.setNaturalRallySet(true);
                }

                rallyPoint.setRallyPoint(combatUnit);
            }

            switch (combatUnit.getUnitType()) {
                case Terran_Marine:
                case Terran_Firebat:
                    if (bunker != null && combatUnit.isInBunker() && gameState.isEnemyInBase() && !enemyWithinBunkerDefenseRange() && !onlyScoutInBase()) {
                        unLoadBunker(combatUnit);
                    }

                    if (bunker != null && bunker.exists() && (bunker.getSpaceRemaining() > 0 || secondBunkerHasSpace()) && !combatUnit.isInBunker() && gameState.isEnemyInBase() && onlyScoutInBase() && combatUnit.getUnitStatus() != UnitStatus.LOAD
                            && !gameState.moveOutConditionsMet()
                            && (mapInfo.getBaseTiles().contains(bunker.getTilePosition()) || mapInfo.getNaturalTiles().contains(bunker.getTilePosition()))) {
                        combatUnit.setUnitStatus(UnitStatus.LOAD);
                    }

                    if (rushUnloadActive && enemyNearBunker()) {
                        rushUnloadActive = false;
                    }
                    else if (rushUnloadActive && gameState.getEnemyOpener() != null && gameState.getEnemyOpener().isStrategyDefended()) {
                        rushUnloadActive = false;
                    }

                    if (bunker != null && combatUnit.isInBunker() && isRushUnloadOpener()
                            && gameState.getEnemyOpener() != null && !gameState.getEnemyOpener().isStrategyDefended()
                            && !enemyNearBunker()) {
                        rushUnloadActive = true;
                        unLoadBunker(combatUnit);
                        combatUnit.setUnitStatus(UnitStatus.RALLY);
                    }

                    bunkerStatus(combatUnit);
                    break;
                case Terran_Medic:
                    ClosestUnit.findClosestFriendlyUnit(combatUnit, combatUnits, UnitType.Terran_Marine);
                    break;
                case Terran_Science_Vessel:
                    Squad vesselSquad = squadManager.getSquadOfUnit(combatUnit);
                    if (vesselSquad != null) {
                        ClosestUnit.findFrontUnit(combatUnit, vesselSquad.getSquadUnits(), gameState.getKnownEnemyUnits());
                    }
                    else {
                        ClosestUnit.findFrontUnit(combatUnit, combatUnits, gameState.getKnownEnemyUnits());
                    }
                    ClosestUnit.priorityTargets(combatUnit, combatUnit.getPriorityTargets(), gameState.getKnownEnemyUnits(), Integer.MAX_VALUE);
                    break;
                default:
                    //nothing
            }

            boolean naturalRally = rallyPoint.getNaturalRallyPoint().toTilePosition().equals(combatUnit.getRallyPoint())
                    || (mapInfo.getNaturalBase() != null && mapInfo.getNaturalBase().getCenter().toTilePosition().equals(combatUnit.getRallyPoint()));

            combatUnit.setInBase(mapInfo.getBaseTiles().contains(combatUnit.getUnit().getTilePosition())
                    || (mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural() || naturalRally) && mapInfo.getNaturalTiles().contains(combatUnit.getUnit().getTilePosition())
                    || combatUnit.getUnit().getDistance(mapInfo.getNaturalBase().getCenter()) < naturalBunkerLeashRange());

            UnitStatus unitStatus = combatUnit.getUnitStatus();

            if (priorityTarget != null) {
                combatUnit.setPriorityEnemyUnit(priorityTarget);

                if (!priorityTargetExists()) {
                    priorityTarget = null;
                    combatUnit.setPriorityEnemyUnit(null);
                }
            }

            if (gameState.moveOutConditionsMet() && !holdAfterRaidLaunch()) {
                if (unitStatus == UnitStatus.RALLY || unitStatus == UnitStatus.SIEGEDEF || unitStatus == UnitStatus.POKE) {
                    if (combatUnit instanceof SiegeTank) {
                        if (((SiegeTank) combatUnit).isSieged() && !visibleTargetInSiegeRange(combatUnit)) {
                            combatUnit.getUnit().unsiege();
                        }
                    }

                    if (combatUnit.getUnitType() == UnitType.Terran_Vulture) {
                        ((Vulture) combatUnit).setLobotomyOverride(true);
                    }

                    combatUnit.setUnitStatus(UnitStatus.ATTACK);
                }
                else if (unitStatus == UnitStatus.LOAD && !bunkerHoldsUnit(combatUnit) && !fleeToProxyBunker(combatUnit) && !fleeToBunker(combatUnit)) {
                    unLoadBunker(combatUnit);
                }
            }
            else if (!gameState.moveOutConditionsMet()) {
                if (canSallyOut()) {
                    if (unitStatus == UnitStatus.RALLY || unitStatus == UnitStatus.SIEGEDEF) {
                        combatUnit.setUnitStatus(UnitStatus.SALLYOUT);
                    }
                    else if (unitStatus == UnitStatus.LOAD && !enemyNearBunker()) {
                        combatUnit.setUnitStatus(UnitStatus.SALLYOUT);
                        unLoadBunker(combatUnit);
                    }

                }
            }

            if ((scouting.isCompletedScout() || scouting.attemptsMaxed()) 
                    && mapInfo.getEnemyMain() != null
                    && !gameState.isEnemyBuildingDiscovered()
                    && new Time(game.getFrameCount()).greaterThan(new Time(5, 0))
                    && (combatUnit.getUnitType() == UnitType.Terran_Marine || combatUnit.getUnitType() == UnitType.Terran_Vulture || combatUnit.getUnitType() == UnitType.Terran_Goliath)
                    && scouts < mapInfo.getMapBases().size()) {
                combatUnit.setUnitStatus(UnitStatus.SCOUT);
                assignScouts(combatUnit);
                scouts++;
            }

            combatUnit.setEnemyInBase(gameState.isEnemyInBase());
            skipRegroupDuringBypass(combatUnit);

            unitStatus = combatUnit.getUnitStatus();

            combatUnit.setDtUndetected(isDTUndetected(combatUnit));

            switch (unitStatus) {
                case ATTACK:
                    if (combatUnit.isInBase() && gameState.isEnemyInBase()
                            && combatUnit.getUnitType() != UnitType.Terran_Science_Vessel
                            && squadManager.getSquadOfUnit(combatUnit) != null) {
                        HashSet<EnemyUnits> inBaseTargets = new HashSet<>(enemyInformation.getEnemiesInBase());
                        inBaseTargets.remove(gameState.getEnemyScout());
                        ClosestUnit.findClosestUnit(combatUnit, inBaseTargets, Integer.MAX_VALUE);

                        if (combatUnit.getEnemyUnit() != null) {
                            combatUnit.setUnitStatus(UnitStatus.DEFEND);
                            break;
                        }
                    }

                    if (gameState.isEnemyBasesGuarded()) {
                        combatUnit.setUnitStatus(UnitStatus.RALLY);
                        break;
                    }

                    if (bypassToEnemyMain(combatUnit)) {
                        break;
                    }

                    HashSet<EnemyUnits> attackCandidates = gameState.getKnownEnemyUnits();
                    if (gameState.getEnemyScout() != null) {
                        attackCandidates = new HashSet<>(attackCandidates);
                        attackCandidates.remove(gameState.getEnemyScout());
                    }
                    if (combatUnit.getUnitType() == UnitType.Terran_Marine || combatUnit.getUnitType() == UnitType.Terran_Firebat) {
                        attackCandidates = rushCandidates(combatUnit, attackCandidates);
                    }
                    if (bypassActive()) {
                        ClosestUnit.findClosestUnit(combatUnit, enemyMainCandidates(combatUnit, attackCandidates), Integer.MAX_VALUE);
                    }
                    else {
                        ClosestUnit.findClosestUnit(combatUnit, attackCandidates, Integer.MAX_VALUE);
                    }

                    if (combatUnit.getUnitType() == UnitType.Terran_Marine || combatUnit.getUnitType() == UnitType.Terran_Firebat) {
                        if (combatUnit.getUnitType() == UnitType.Terran_Marine && (fleeToProxyBunker(combatUnit) || fleeToBunker(combatUnit))) {
                            combatUnit.setUnitStatus(UnitStatus.LOAD);
                            break;
                        }
                        if (rushBuilderTarget(combatUnit)) {
                            break;
                        }
                        if (pursueToEnemyMain(combatUnit)) {
                            break;
                        }
                        if (combatUnit.isInRangeOfThreat() && typeOfThreat(combatUnit) == UnitType.Zerg_Lurker) {
                            avoidThreat(combatUnit);
                            combatUnit.setUnitStatus(UnitStatus.AVOID);
                            continue;
                        }
                        else if (combatUnit.isInRangeOfThreat() && combatUnit.hasTankSupport()) {
                            avoidThreat(combatUnit);
                            combatUnit.setUnitStatus(UnitStatus.AVOID);
                            continue;
                        }
                        combatUnit.attack();
                        break;
                    }



                    if (combatUnit.isDtUndetected()) {
                        combatUnit.setUnitStatus(UnitStatus.RETREAT);
                        break;
                    }

                    if (combatUnit.isInRangeOfThreat() && !(combatUnit instanceof SiegeTank && ((SiegeTank) combatUnit).isSieged())) {
                        avoidThreat(combatUnit);
                        combatUnit.setUnitStatus(UnitStatus.AVOID);
                        break;
                    }

                    combatUnit.attack();
                    break;
                case RALLY:
                    //Avoid units who can't shoot up trying to defend against air
                    if (gameState.isEnemyInBase() && gameState.enemyFlyerInBase() && combatUnit.getUnitType().airWeapon().targetsAir()) {
                        combatUnit.setEnemyInBase(true);
                        ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), Integer.MAX_VALUE);
                    }
                    else if (gameState.isEnemyInBase() && !gameState.enemyFlyerInBase()) {
                        combatUnit.setEnemyInBase(true);
                        ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), 900);
                    }
                    else if (priorityTarget != null) {
                        combatUnit.setEnemyInBase(true);
                        combatUnit.setEnemyUnit(priorityTarget);
                    }
                    else {
                        combatUnit.setEnemyInBase(false);
                        ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), 224);
                    }

                    if (obstructingBuild(combatUnit)) {
                        break;
                    }

                    if (combatUnit.isDtUndetected()) {
                        combatUnit.setUnitStatus(UnitStatus.RETREAT);
                        break;
                    }

                    if (combatUnit.isInRangeOfThreat()) {
                        avoidThreat(combatUnit);
                        combatUnit.setUnitStatus(UnitStatus.RETREAT);
                        break;
                    }

                    if (leashToCloseBunker(combatUnit, rushBunker, gameState.getKnownEnemyUnits())) {
                        break;
                    }

                    rallyClockReset(combatUnit);
                    combatUnit.rally();
                    break;
                case LOAD:
                    if (proxyBunkerSally(combatUnit)) {
                        break;
                    }

                    loadBunker(combatUnit);
                    break;
                case DEFEND:
                    HashSet<EnemyUnits> defendCandidates = gameState.getKnownEnemyUnits();
                    if (gameState.moveOutConditionsMet()) {
                        defendCandidates = new HashSet<>(defendCandidates);
                        defendCandidates.removeIf(eu -> eu.getEnemyType().isWorker());
                    }
                    else if (gameState.getEnemyScout() != null) {
                        defendCandidates = new HashSet<>(defendCandidates);
                        defendCandidates.remove(gameState.getEnemyScout());
                    }

                    if (gameState.isEnemyInBase()) {
                        HashSet<EnemyUnits> inBaseTargets = new HashSet<>(enemyInformation.getEnemiesInBase());
                        inBaseTargets.remove(gameState.getEnemyScout());
                        combatUnit.setEnemyInBase(true);
                        ClosestUnit.findClosestUnit(combatUnit, inBaseTargets, Integer.MAX_VALUE);
                    }
                    else if (priorityTarget != null) {
                        combatUnit.setEnemyInBase(true);
                        combatUnit.setEnemyUnit(priorityTarget);
                    }
                    else {
                        combatUnit.setEnemyInBase(false);
                        ClosestUnit.findClosestUnit(combatUnit, defendCandidates, 250);
                    }

                    if (obstructingBuild(combatUnit)) {
                        break;
                    }

                    if (combatUnit.isDtUndetected()) {
                        combatUnit.setUnitStatus(UnitStatus.RETREAT);
                        break;
                    }

                    if (combatUnit.isInRangeOfThreat()) {
                        avoidThreat(combatUnit);
                        combatUnit.setUnitStatus(UnitStatus.RETREAT);
                        break;
                    }

                    if (leashToCloseBunker(combatUnit, rushBunker, defendCandidates)) {
                        break;
                    }

                    rallyClockReset(combatUnit);
                    combatUnit.defend();
                    break;
                case RETREAT:
                    if (!combatUnit.isInRangeOfThreat()) {
                        ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), Integer.MAX_VALUE);
                    }
                    else {
                        avoidThreat(combatUnit);
                    }

                    combatUnit.retreat();
                    break;
                case SCOUT:
                    scoutBases();
                    break;
                case ADDON:
                    scanInvisibleUnits(combatUnit);
                    scanEnemySiegeTanks(combatUnit);
                    break;
                case OBSTRUCTING:
                    if (!obstructingBuild(combatUnit)) {
                        combatUnit.setUnitStatus(UnitStatus.RALLY);
                    }

                    if (combatUnit instanceof SiegeTank && ((SiegeTank) combatUnit).isSieged()) {
                        combatUnit.getUnit().unsiege();
                        break;
                    }

                    moveFromObstruction(combatUnit);
                    break;
                case SIEGEDEF:
                    if (obstructingBuild(combatUnit)) {
                        break;
                    }

                    ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), 900);
                    if (gameState.isEnemyInBase()) {
                        combatUnit.setEnemyInBase(true);
                    }

                    ((SiegeTank) combatUnit).siegeDef(gameState.getBuildTiles().getNaturalChokeBunker());
                    break;
                case HUNTING:
                    ClosestUnit.priorityTargets(combatUnit, combatUnit.getPriorityTargets(), gameState.getKnownEnemyUnits(), Integer.MAX_VALUE);
                    combatUnit.hunting();
                    break;
                case AVOID:
                    if (combatUnit.getUnitType() == UnitType.Terran_Marine
                            && !combatUnit.hasTankSupport()
                            && typeOfThreat(combatUnit) != UnitType.Zerg_Lurker) {
                        combatUnit.setUnitStatus(UnitStatus.ATTACK);
                        break;
                    }

                    combatUnit.avoid();
                    avoidThreat(combatUnit);
                    break;
                case SALLYOUT:
                    if (!canSallyOut()) {
                        combatUnit.setUnitStatus(UnitStatus.RALLY);
                    }
                    else {
                        ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), 600);
                        combatUnit.sallyOut();
                    }
                    break;
                case LIFTABLE:
                    if (combatUnit.getUnitType() == UnitType.Terran_Engineering_Bay) {
                        if (floatEbayToThirdChoke(combatUnit)) {
                            break;
                        }

                        if (gameState.getBunkerPosition() != null && mapInfo.getNaturalBase() != null) {
                            switch (gameState.getEnemyRace()) {
                                case Terran:
                                    if (!gameState.isEnemyInNatural() || mapInfo.hasBunkerInNatural()) {
                                        ((Building) combatUnit).liftedBuildings(gameState.getBunkerPosition().toPosition(), mapInfo.getNaturalBase().getCenter());
                                    }
                                    break;
                                case Protoss:
                                    TilePosition landPosition = gameState.getBuildTiles().getNaturalBunkerEbayPosition();

                                    if (landPosition != null && (!gameState.isEnemyInNatural() || mapInfo.hasBunkerInNatural()) && !gameState.moveOutConditionsMet()) {
                                        if (!combatUnit.getUnit().isLifted() && combatUnit.getUnit().getTilePosition().equals(landPosition)) {
                                            ((Building) combatUnit).setInWall(true);
                                        }
                                        combatUnit.getUnit().land(landPosition);
                                    }
                                    else {
                                        if (combatUnit.getRallyPoint() != null) {
                                            combatUnit.getUnit().move(combatUnit.getRallyPoint().toPosition());
                                        }
                                    }
                                default:
                                    //do nothing    
                            }
                        }
                    }
                    else if (combatUnit.getUnitType() == UnitType.Terran_Barracks) {
                        if (floatBarracksForTankVision(combatUnit)) {
                            break;
                        }

                        TilePosition landPosition = gameState.getBuildTiles().getNaturalBunkerBarracksPosition();

                        if (landPosition != null && !combatUnit.getUnit().isLifted() && combatUnit.getUnit().getTilePosition().equals(landPosition)) {
                            ((Building) combatUnit).setInWall(true);
                        }
                    }
                    break;
                case REGROUP:
                    if (combatUnit.isInBase() && gameState.isEnemyInBase()
                            && combatUnit.getUnitType() != UnitType.Terran_Science_Vessel
                            && squadManager.getSquadOfUnit(combatUnit) != null) {
                        HashSet<EnemyUnits> inBaseTargets = new HashSet<>(enemyInformation.getEnemiesInBase());
                        inBaseTargets.remove(gameState.getEnemyScout());
                        ClosestUnit.findClosestUnit(combatUnit, inBaseTargets, Integer.MAX_VALUE);

                        if (combatUnit.getEnemyUnit() != null) {
                            combatUnit.setUnitStatus(UnitStatus.DEFEND);
                            break;
                        }
                    }

                    ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), Integer.MAX_VALUE);
                    combatUnit.regroup();
                    break;
                case POKE:
                    if (combatUnit.isDtUndetected()) {
                        combatUnit.setUnitStatus(UnitStatus.RETREAT);
                        break;
                    }

                    if (combatUnit.getUnitType() == UnitType.Terran_Vulture && gameState.isEnemyInBase()) {
                        boolean meleeEnemyInBaseNear = false;
                        for (EnemyUnits eu : gameState.getKnownEnemyUnits()) {
                            if (eu.getEnemyPosition() == null) {
                                continue;
                            }
                            if (eu.getEnemyType().groundWeapon().maxRange() >= 32) {
                                continue;
                            }
                            TilePosition euTile = eu.getEnemyUnit().getTilePosition();
                            boolean inBase = mapInfo.getBaseTiles().contains(euTile)
                                    || mapInfo.getMinBaseTiles().contains(euTile)
                                    || ((mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural()) && mapInfo.getNaturalTiles().contains(euTile));
                            if (!inBase) {
                                continue;
                            }
                            if (combatUnit.getUnit().getDistance(eu.getEnemyPosition()) < 500) {
                                meleeEnemyInBaseNear = true;
                                break;
                            }
                        }
                        if (meleeEnemyInBaseNear) {
                            combatUnit.setUnitStatus(UnitStatus.DEFEND);
                            break;
                        }
                    }

                    ClosestUnit.findClosestUnit(combatUnit, gameState.getKnownEnemyUnits(), Integer.MAX_VALUE);

                    if (game.self().hasResearched(TechType.Spider_Mines)
                            && combatUnit.getUnit().getSpiderMineCount() > 0) {
                        if (new Time(game.getFrameCount()).lessThanOrEqual(new Time(9, 30))) {
                            if (gameState.getEnemyOpener() == null 
                                    || (gameState.getEnemyOpener() != null && defendedEnemyOpener)
                                    && mapInfo.getNaturalBase() != null 
                                    && gameState.getKnownEnemyUnits().stream().noneMatch(eu -> eu.getEnemyPosition() != null 
                                        && eu.getEnemyPosition().getDistance(mapInfo.getNaturalBase().getCenter()) < 500)) {
                                ((Vulture) combatUnit).mineEnemyExpansions(claimedVultureBases);
                            }
                        }
                        else if (((Vulture) combatUnit).isMiningExpansion()) {
                            ((Vulture) combatUnit).resetExpansionMining();
                        }
                    }

                    combatUnit.poke();
                    break;
                case RUNBY:
                    ClosestUnit.findClosestWorkerOrEnemy(combatUnit, gameState.getKnownEnemyUnits(), 200);
                    combatUnit.runby();
                    break;
                default:
                    //nothing
            }
        }
    }

    private void flyNaturalBaseCC() {
        if (mapInfo.getOwnedBases().contains(mapInfo.getNaturalBase())) {
            return;
        }

        TilePosition ccTile = gameState.getBuildTiles().getMainBaseCCTile();
        if (ccTile == null) {
            return;
        }

        if (naturalBaseCC == null || !naturalBaseCC.exists()) {
            for (Unit unit : game.self().getUnits()) {
                if (unit.getType() == UnitType.Terran_Command_Center
                        && unit.isCompleted()
                        && !unit.isLifted()
                        && unit.getTilePosition().equals(ccTile)) {
                    naturalBaseCC = unit;
                    break;
                }
            }
        }

        if (naturalBaseCC == null || !naturalBaseCC.exists()) {
            return;
        }

        if (!naturalBaseCC.isLifted() && naturalBaseCC.getDistance(mapInfo.getNaturalBase().getCenter()) < 50) {
            mapInfo.claimNatural();
            naturalBaseCC = null;
            return;
        }

        int tankCount = unitCount.getOrDefault(UnitType.Terran_Siege_Tank_Tank_Mode, 0)
                + unitCount.getOrDefault(UnitType.Terran_Siege_Tank_Siege_Mode, 0);

        if (!naturalBaseCC.isLifted()) {
            if (!gameState.isEnemyInNatural() && (tankCount >= 2 || gameState.getEnemyRace() == Race.Zerg)) {
                naturalBaseCC.lift();
                queueNaturalBunker();
            }
            return;
        }
        else {
            if (gameState.isEnemyInNatural()) {
                naturalBaseCC.move(gameState.getBuildTiles().getMainBaseCCTile().toPosition());
                return;
            }
        }

        Position naturalCenter = mapInfo.getNaturalBase().getCenter();

        if (naturalBaseCC.getDistance(naturalCenter) > 32) {
            naturalBaseCC.move(naturalCenter);

            return;
        }
        naturalBaseCC.land(mapInfo.getNaturalBase().getLocation());
    }

    private void endNaturalDepotPush() {
        BuildPivot pivot = gameState.getSelectedPivot();
        if (pivot == null || !pivot.isNaturalDepotKilled() || pivot.isNaturalDepotPushOver()) {
            return;
        }

        float armySupply = 0;
        for (CombatUnits combatUnit : combatUnits) {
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

        if (enemyArmySupply > armySupply) {
            pivot.setNaturalDepotPushOver(true);
        }
    }

    private void pivotRushRecall() {
        if (pivotRushCompleted) {
            return;
        }

        BuildPivot pivot = gameState.getSelectedPivot();
        if (pivot == null || pivot.isRushActive() || gameState.moveOutConditionsMet()) {
            return;
        }

        boolean proxyBunkerStanding = bunker != null && bunker.exists()
                && !mapInfo.getBaseTiles().contains(bunker.getTilePosition())
                && !mapInfo.getNaturalTiles().contains(bunker.getTilePosition());

        if (proxyBunkerStanding && enemyInformation.getEnemyArmySupply() < 4
                && new Time(game.getFrameCount()).lessThanOrEqual(new Time(6, 30))) {
            return;
        }

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitStatus() == UnitStatus.ATTACK) {
                combatUnit.setUnitStatus(UnitStatus.RALLY);
            }
        }

        pivotRushCompleted = true;
    }

    private void recallBrokenAttack() {
        if (gameState.moveOutConditionsMet()) {
            return;
        }

        BuildPivot pivot = gameState.getSelectedPivot();

        if (pivot == null || pivot.buildType() != BuildType.BIO) {
            return;
        }

        HashMap<UnitType, Integer> moveOutCondition = gameState.getOpenerMoveOutCondition();

        if (moveOutCondition == null) {
            return;
        }

        int requiredInfantry = moveOutCondition.getOrDefault(UnitType.Terran_Marine, 0);
        int attackingInfantry = 0;

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitStatus() != UnitStatus.ATTACK) {
                continue;
            }

            if (combatUnit.getUnitType() == UnitType.Terran_Marine || combatUnit.getUnitType() == UnitType.Terran_Firebat) {
                attackingInfantry++;
            }
        }

        if (attackingInfantry * 2 >= requiredInfantry) {
            return;
        }

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitStatus() != UnitStatus.ATTACK) {
                continue;
            }

            if (combatUnit instanceof SiegeTank && ((SiegeTank) combatUnit).isSieged()) {
                continue;
            }

            combatUnit.setUnitStatus(UnitStatus.RALLY);
        }
    }

    private void queueNaturalBunker() {
        TilePosition naturalBunkerTile = gameState.getBuildTiles().getNaturalChokeBunker();
        if (naturalBunkerTile == null || mapInfo.hasBunkerInNatural()) {
            return;
        }

        boolean alreadyQueued = gameState.getProductionQueue().stream()
                .anyMatch(pi -> pi.getUnitType() == UnitType.Terran_Bunker
                        && naturalBunkerTile.equals(pi.getBuildPosition())
                        && pi.getPlannedItemStatus() != PlannedItemStatus.COMPLETE);

        if (!alreadyQueued) {
            gameState.getProductionQueue().add(
                    new PlannedItem(UnitType.Terran_Bunker, 0, PlannedItemType.BUILDING, naturalBunkerTile, 3));
        }
    }

    private void loadBunker(CombatUnits combatUnit) {
        if (bunker == null) {
            return;
        }

        Unit targetBunker = bunker;
        if (bunker.getSpaceRemaining() <= 0 && secondBunkerHasSpace()) {
            targetBunker = secondBunker;
        }

        if (!combatUnit.getUnit().isLoaded() && !combatUnit.getUnit().load(targetBunker)) {
            if (combatUnit.isInBunker()) {
                bunkerLoad--;
            }
            combatUnit.setInBunker(false);
            combatUnit.setUnitStatus(UnitStatus.RALLY);
            return;
        }

        if (!combatUnit.isInBunker()) {
            bunkerLoad++;
        }

        combatUnit.setInBunker(true);
    }

    private void unLoadBunker(CombatUnits combatUnit) {
        if (bunker != null) {
            bunker.unloadAll();
        }
        if (secondBunker != null) {
            secondBunker.unloadAll();
        }
        bunkerLoad = 0;
        combatUnit.setInBunker(false);

        boolean bunkerAtHome = bunker != null
                && (mapInfo.getBaseTiles().contains(bunker.getTilePosition())
                    || mapInfo.getNaturalTiles().contains(bunker.getTilePosition()));

        if (canSallyOut()) {
            combatUnit.setUnitStatus(UnitStatus.SALLYOUT);
        }
        else if (gameState.isEnemyInBase() && bunkerAtHome) {
            combatUnit.setUnitStatus(UnitStatus.DEFEND);
        }
        else if (gameState.moveOutConditionsMet()) {
            combatUnit.setUnitStatus(UnitStatus.ATTACK);
        }
        else {
            combatUnit.setUnitStatus(UnitStatus.RALLY);
        }
    }

    private boolean secondBunkerHasSpace() {
        return secondBunker != null && secondBunker.exists() && secondBunker.getSpaceRemaining() > 0;
    }

    private void bunkerStatus(CombatUnits combatUnit) {
        if (bunker == null || !bunker.exists()) {
            if (combatUnit.getUnitStatus() == UnitStatus.LOAD) {
                combatUnit.setUnitStatus(UnitStatus.RALLY);
                combatUnit.setInBunker(false);
                bunkerLoad--;
            }

            return;
        }

        if (rushUnloadActive) {
            return;
        }

        if (gameState.isEnemyInBase() && !enemyWithinBunkerDefenseRange()) {
            return;
        }

        //temp to allow early marines to clean up inside the base
        if (gameState.getEnemyOpener() != null) {
            if (gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.SCVRUSH && gameState.isEnemyInBase()) {
                if (bunkerLoad >= 1) {;
                    return;
                }
            }
        }

        int bunkerCapacity = 4;
        if (secondBunker != null && secondBunker.exists()) {
            bunkerCapacity = 8;
        }

        if (bunkerLoad >= bunkerCapacity) {
            return;
        }

        boolean bunkerAtHome = mapInfo.getBaseTiles().contains(bunker.getTilePosition())
                || mapInfo.getNaturalTiles().contains(bunker.getTilePosition());
        BuildPivot pivot = gameState.getSelectedPivot();
        boolean rushActive = pivot != null && pivot.isRushActive();

        if (!combatUnit.isInBunker() && priorityTarget == null
                && (combatUnit.getUnitStatus() == UnitStatus.RALLY || combatUnit.getUnitStatus() == UnitStatus.DEFEND)
                && (bunkerAtHome || rushActive)) {

            combatUnit.setUnitStatus(UnitStatus.LOAD);
        }

        if (bunkerHoldsUnit(combatUnit) && combatUnit.getUnit().getDistance(bunker.getPosition()) < 200) {
            combatUnit.setUnitStatus(UnitStatus.LOAD);
        }
    }

    private Unit findRushBunker() {
        if (gameState.getEnemyOpener() == null
                || gameState.getEnemyOpener().getStrategyName() != EnemyStrategyName.FOURPOOL
                || gameState.getEnemyOpener().isStrategyDefended()) {
            return null;
        }

        int infantryCount = 0;
        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitType() == UnitType.Terran_Marine || combatUnit.getUnitType() == UnitType.Terran_Firebat) {
                infantryCount++;
            }
        }

        if (infantryCount >= 8) {
            return null;
        }

        for (Unit building : gameState.getAllBuildings()) {
            if (building.getType() == UnitType.Terran_Bunker
                    && building.getTilePosition().equals(gameState.getBuildTiles().getCloseBunkerTile())) {
                return building;
            }
        }

        return null;
    }

    private boolean leashToCloseBunker(CombatUnits combatUnit, Unit rushBunker, HashSet<EnemyUnits> candidates) {
        if (rushBunker == null || combatUnit.getUnitType() != UnitType.Terran_Marine) {
            return false;
        }

        HashSet<EnemyUnits> leashCandidates = new HashSet<>();

        for (EnemyUnits enemyUnit : candidates) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (rushBunker.getDistance(enemyUnit.getEnemyPosition()) < 300) {
                leashCandidates.add(enemyUnit);
            }
        }

        ClosestUnit.findClosestUnit(combatUnit, leashCandidates, Integer.MAX_VALUE);

        if (combatUnit.getEnemyUnit() == null || rushBunker.getDistance(combatUnit.getUnit().getPosition()) > 200) {
            combatUnit.getUnit().move(rushBunker.getPosition());
            return true;
        }

        combatUnit.attack();
        return true;
    }

    private boolean pursueToEnemyMain(CombatUnits combatUnit) {
        BuildPivot pivot = gameState.getSelectedPivot();
        if (combatUnit.getEnemyUnit() != null || pivot == null || !pivot.isNaturalDepotKilled() || mapInfo.getEnemyMain() == null
                || new Time(game.getFrameCount()).greaterThan(new Time(6, 30))) {
            return false;
        }

        combatUnit.getUnit().attack(mapInfo.getEnemyMain().getCenter());
        return true;
    }

    private boolean rushBuilderTarget(CombatUnits combatUnit) {
        BuildPivot pivot = gameState.getSelectedPivot();
        if (pivot == null || pivot.proxyBuildings().isEmpty()) {
            return false;
        }

        boolean pursuitActive = pivot.isNaturalDepotKilled() && new Time(game.getFrameCount()).lessThanOrEqual(new Time(6, 30));
        if (!pivot.isRushActive() && !pursuitActive) {
            return false;
        }

        EnemyUnits currentTarget = combatUnit.getEnemyUnit();
        if (currentTarget != null && !currentTarget.getEnemyType().isBuilding() && !currentTarget.getEnemyType().isWorker()) {
            return false;
        }

        EnemyUnits builder = ClosestUnit.findConstructingWorker(combatUnit.getUnit().getPosition(), gameState.getKnownEnemyUnits(), 288);
        if (builder == null) {
            return false;
        }

        attackConstructingWorker(combatUnit, builder);
        return true;
    }

    private void attackConstructingWorker(CombatUnits combatUnit, EnemyUnits builder) {
        combatUnit.setEnemyUnit(builder);

        Unit orderTarget = combatUnit.getUnit().getOrderTarget();
        if (orderTarget != null && orderTarget.getID() == builder.getEnemyID()) {
            return;
        }

        combatUnit.getUnit().attack(builder.getEnemyUnit());
    }

    private HashSet<EnemyUnits> rushCandidates(CombatUnits combatUnit, HashSet<EnemyUnits> candidates) {
        BuildPivot pivot = gameState.getSelectedPivot();
        if (pivot == null || pivot.proxyBuildings().isEmpty()) {
            return candidates;
        }

        boolean pursuitActive = pivot.isNaturalDepotKilled() && new Time(game.getFrameCount()).lessThanOrEqual(new Time(6, 30));
        if (!pivot.isRushActive() && !pursuitActive) {
            return candidates;
        }

        boolean pursuitOnly = pursuitActive && !pivot.isRushActive();

        HashSet<EnemyUnits> rushTargets = new HashSet<>();
        for (EnemyUnits enemyUnit : candidates) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (enemyUnit.getEnemyType().isBuilding()) {
                if (!pursuitOnly || mapInfo.isInEnemyMain(enemyUnit.getEnemyPosition().toTilePosition())) {
                    rushTargets.add(enemyUnit);
                }
                continue;
            }

            if (combatUnit.getUnit().getDistance(enemyUnit.getEnemyPosition()) < 288) {
                rushTargets.add(enemyUnit);
            }
        }

        if (rushTargets.isEmpty() && !pursuitOnly) {
            return candidates;
        }

        return rushTargets;
    }

    private boolean fleeToProxyBunker(CombatUnits combatUnit) {
        BuildPivot pivot = gameState.getSelectedPivot();
        if (pivot == null || !pivot.isRushActive() || !pivot.proxyBuildings().contains(UnitType.Terran_Bunker)) {
            return false;
        }

        if (bunker == null || !bunker.exists()) {
            return false;
        }

        if (mapInfo.getBaseTiles().contains(bunker.getTilePosition()) || mapInfo.getNaturalTiles().contains(bunker.getTilePosition())) {
            return false;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (enemyUnit.getEnemyType().isBuilding()) {
                continue;
            }

            if (!enemyUnit.getEnemyUnit().isVisible()) {
                continue;
            }

            if (combatUnit.getUnit().getDistance(enemyUnit.getEnemyPosition()) < 288) {
                return true;
            }
        }

        return false;
    }

    private boolean proxyBunkerSally(CombatUnits combatUnit) {
        if (bunker == null || !bunker.exists()) {
            return false;
        }

        BuildPivot pivot = gameState.getSelectedPivot();
        if (pivot == null || !pivot.proxyBuildings().contains(UnitType.Terran_Bunker)) {
            return false;
        }

        if (mapInfo.getBaseTiles().contains(bunker.getTilePosition()) || mapInfo.getNaturalTiles().contains(bunker.getTilePosition())) {
            return false;
        }

        Base rushBase = mapInfo.getEnemyRushTargetBase(gameState.getKnownEnemyUnits());
        if (rushBase == null) {
            return false;
        }

        HashSet<TilePosition> rushBaseTiles = mapInfo.getBaseTilesAllBases().get(rushBase);
        if (rushBaseTiles == null) {
            return false;
        }

        Position marinePosition = combatUnit.getUnit().getPosition();
        if (combatUnit.getUnit().isLoaded()) {
            marinePosition = bunker.getPosition();
        }

        EnemyUnits closestWorker = null;
        double closestDistance = Double.MAX_VALUE;

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null || enemyUnit.getEnemyUnit() == null || !enemyUnit.getEnemyUnit().isVisible()) {
                continue;
            }

            double distance = marinePosition.getDistance(enemyUnit.getEnemyPosition());

            if (enemyUnit.getEnemyType().isBuilding()) {
                if (enemyUnit.getEnemyType() == UnitType.Terran_Bunker && enemyUnit.getEnemyUnit().isCompleted() && distance < 288) {
                    return false;
                }
                continue;
            }

            if (!enemyUnit.getEnemyType().isWorker()) {
                if (distance < 288) {
                    return false;
                }
                continue;
            }

            if (distance < 288 && enemyUnit.getEnemyUnit().isAttacking()) {
                return false;
            }

            if (!rushBaseTiles.contains(enemyUnit.getEnemyPosition().toTilePosition())) {
                continue;
            }

            if (distance < closestDistance) {
                closestDistance = distance;
                closestWorker = enemyUnit;
            }
        }

        EnemyUnits builder = ClosestUnit.findConstructingWorker(marinePosition, gameState.getKnownEnemyUnits(), 288);
        if (builder != null) {
            closestWorker = builder;
        }

        if (closestWorker == null) {
            return false;
        }

        if (combatUnit.isInBunker()) {
            bunkerLoad--;
            combatUnit.setInBunker(false);
        }

        if (combatUnit.getUnit().isLoaded()) {
            bunker.unload(combatUnit.getUnit());
            return true;
        }

        if (builder != null) {
            attackConstructingWorker(combatUnit, builder);
            return true;
        }

        combatUnit.setEnemyUnit(closestWorker);
        combatUnit.attack();
        return true;
    }

    private boolean fleeToBunker(CombatUnits combatUnit) {
        if (bunker == null || !bunker.exists()) {
            return false;
        }

        if (combatUnit.getUnit().getDistance(bunker) > 600) {
            return false;
        }

        boolean holding = combatUnit.getUnitStatus() == UnitStatus.LOAD;
        if (!holding && !combatUnit.getUnit().isUnderAttack()) {
            return false;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null || enemyUnit.getEnemyUnit() == null || !enemyUnit.getEnemyUnit().isVisible()) {
                continue;
            }

            UnitType enemyType = enemyUnit.getEnemyType();
            if (enemyType.isWorker() || enemyType.isBuilding() || enemyType.groundWeapon().maxRange() <= 32) {
                continue;
            }

            int fleeRange = enemyType.groundWeapon().maxRange() + 32;
            if (holding) {
                fleeRange = 288;
            }

            if (combatUnit.getUnit().getDistance(enemyUnit.getEnemyPosition()) <= fleeRange) {
                return true;
            }
        }

        return false;
    }

    private boolean canSallyOut() {
        if (!gameState.isBeingSieged()) {
            return false;
        }

        if (game.self().hasResearched(TechType.Tank_Siege_Mode)) {
            return false;
        }

        int enemyTanks = 0;
        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyType() == UnitType.Terran_Siege_Tank_Tank_Mode
                    || enemyUnit.getEnemyType() == UnitType.Terran_Siege_Tank_Siege_Mode) {
                enemyTanks++;
            }
        }

        return enemyTanks < 5;
    }

    private boolean visibleTargetInSiegeRange(CombatUnits combatUnit) {
        if (combatUnit.getUnit().getPosition() == null) {
            return false;
        }

        int siegeRange = UnitType.Terran_Siege_Tank_Siege_Mode.groundWeapon().maxRange();

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null || enemyUnit.getEnemyType() == null) {
                continue;
            }

            if (!enemyUnit.getEnemyUnit().isVisible()) {
                continue;
            }

            if (enemyUnit.getEnemyType().isWorker() || enemyUnit.getEnemyType().isFlyer()) {
                continue;
            }

            if (combatUnit.getUnit().getDistance(enemyUnit.getEnemyPosition()) <= siegeRange) {
                return true;
            }
        }

        return false;
    }

    private boolean enemyNearBunker() {
        if (bunker == null) {
            return false;
        }

        if (bunker.isUnderAttack()) {
            return true;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (enemyUnit.getEnemyPosition().getDistance(bunker.getPosition()) < 192) {
                return true;
            }
        }
        return false;
    }

    private boolean bunkerHoldsUnit(CombatUnits combatUnit) {
        if (!enemyNearBunker()) {
            return false;
        }

        if (combatUnit.getUnit().isLoaded()) {
            return true;
        }

        boolean bunkerAtHome = mapInfo.getBaseTiles().contains(bunker.getTilePosition())
                || mapInfo.getNaturalTiles().contains(bunker.getTilePosition());

        if (bunkerAtHome) {
            return true;
        }

        return fleeToProxyBunker(combatUnit);
    }

    private boolean enemyWithinBunkerDefenseRange() {
        if (bunker == null) {
            return false;
        }

        if (bunker.isUnderAttack()) {
            return true;
        }

        int bunkerRange = UnitType.Terran_Marine.groundWeapon().maxRange() + 32;

        if (game.self().getUpgradeLevel(UpgradeType.U_238_Shells) > 0) {
            bunkerRange += 32;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            double bunkerDistance = enemyUnit.getEnemyPosition().getDistance(bunker.getPosition());

            if (enemyUnit.getEnemyType().isBuilding() || enemyUnit.getEnemyType().isWorker()) {
                if (bunkerDistance > bunkerRange) {
                    continue;
                }

                return true;
            }

            if (bunkerDistance < 225) {
                return true;
            }
        }
        return false;
    }

    private boolean onlyScoutInBase() {
        if (gameState.getEnemyScout() == null) {
            return false;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit == gameState.getEnemyScout()) {
                continue;
            }

            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            TilePosition enemyTile = enemyUnit.getEnemyUnit().getTilePosition();
            boolean inBase = mapInfo.getBaseTiles().contains(enemyTile)
                    || mapInfo.getMinBaseTiles().contains(enemyTile)
                    || ((mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural()) && mapInfo.getNaturalTiles().contains(enemyTile));
            if (inBase) {
                return false;
            }
        }

        return true;
    }

    private void assignScouts(CombatUnits combatUnit) {
        for (Base base : mapInfo.getMapBases()) {
            if (designatedScouts.containsKey(base)) {
                continue;
            }

            designatedScouts.put(base, combatUnit);
            break;

        }
    }

    private void unassignScout(CombatUnits combatUnit) {
        for (Base base : designatedScouts.keySet()) {
            if (designatedScouts.get(base).getUnitID() == combatUnit.getUnitID()) {
                designatedScouts.remove(base);
                scouts--;
                break;
            }
        }
    }

    private void scoutBases() {
        for (Base base : designatedScouts.keySet()) {
            CombatUnits scout = designatedScouts.get(base);

            scout.getUnit().attack(base.getCenter());

            if (gameState.isEnemyBuildingDiscovered()) {
                scout.setUnitStatus(UnitStatus.RALLY);
            }
        }

        if (gameState.isEnemyBuildingDiscovered()) {
            scouts = 0;
            designatedScouts.clear();
        }
    }

    private void rallyClockReset(CombatUnits combatUnit) {
        combatUnit.setResetClock(combatUnit.getResetClock() + 8);

        if (new Time(combatUnit.getResetClock()).greaterThan(new Time(1, 30))) {
            rallyPoint.setRallyPoint(combatUnit);
            combatUnit.setResetClock(0);
        }
    }

    private void refreshSiegedNaturalRally() {
        boolean sieged = rallyPoint.isNaturalRallySieged();
        if (sieged == naturalRallySieged) {
            return;
        }

        naturalRallySieged = sieged;

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.hasStaticStatus()) {
                continue;
            }

            rallyPoint.setRallyPoint(combatUnit);
        }
    }

    private boolean isRushUnloadOpener() {
        if (gameState.getEnemyOpener() == null) {
            return false;
        }

        switch (gameState.getEnemyOpener().getStrategyName()) {
            case SHUTTLERUSH:
                return true;
            default:
                return false;
        }
    }

    private boolean bypassActive() {
        EnemyStrategy enemyOpener = gameState.getEnemyOpener();
        if (enemyOpener == null || !enemyOpener.isBypassNatural() || mapInfo.getEnemyMain() == null) {
            return false;
        }

        return !new Time(game.getFrameCount()).greaterThan(enemyOpener.getBypassTime());
    }

    private boolean bypassToEnemyMain(CombatUnits combatUnit) {
        if (!bypassActive() || mapInfo.isInEnemyMain(combatUnit.getUnit().getTilePosition())) {
            return false;
        }

        combatUnit.getUnit().move(mapInfo.getEnemyMain().getCenter());
        return true;
    }

    private HashSet<EnemyUnits> enemyMainCandidates(CombatUnits combatUnit, HashSet<EnemyUnits> candidates) {
        HashSet<EnemyUnits> mainCandidates = new HashSet<>();
        boolean enemyUnitNearby = false;

        for (EnemyUnits enemyUnit : candidates) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (!mapInfo.isInEnemyMain(enemyUnit.getEnemyPosition().toTilePosition())) {
                continue;
            }

            mainCandidates.add(enemyUnit);

            if (!enemyUnit.getEnemyType().isBuilding()
                    && enemyUnit.getEnemyType() != UnitType.Zerg_Larva
                    && enemyUnit.getEnemyType() != UnitType.Zerg_Overlord
                    && enemyUnit.getEnemyType() != UnitType.Zerg_Egg
                    && combatUnit.getUnit().getDistance(enemyUnit.getEnemyPosition()) < 250) {
                enemyUnitNearby = true;
            }
        }

        if (enemyUnitNearby) {
            mainCandidates.removeIf(eu -> eu.getEnemyType().isBuilding());
        }

        if (mainCandidates.isEmpty()) {
            return candidates;
        }

        return mainCandidates;
    }

    private boolean holdAfterRaidLaunch() {
        if (!bypassActive() || raidLaunchFrame < 0) {
            return false;
        }

        return true;
    }

    private void latchRaidLaunch() {
        if (raidLaunchFrame >= 0 || !bypassActive() || !gameState.moveOutConditionsMet()) {
            return;
        }

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitStatus() != UnitStatus.ATTACK) {
                continue;
            }

            if (combatUnit.getUnitType() == UnitType.Terran_Marine || combatUnit.getUnitType() == UnitType.Terran_Firebat) {
                raidLaunchFrame = game.getFrameCount();
                return;
            }
        }
    }

    private void recallAbortedRaid() {
        if (raidRecalled || raidLaunchFrame < 0) {
            return;
        }

        EnemyStrategy enemyOpener = gameState.getEnemyOpener();

        if (enemyOpener == null || enemyOpener.getStrategyName() != EnemyStrategyName.THREEHATCHBEFOREPOOL || enemyOpener.isBypassNatural()) {
            return;
        }

        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitStatus() != UnitStatus.ATTACK) {
                continue;
            }

            if (combatUnit.getUnitType() != UnitType.Terran_Marine && combatUnit.getUnitType() != UnitType.Terran_Firebat) {
                continue;
            }

            combatUnit.setUnitStatus(UnitStatus.RALLY);
        }

        raidRecalled = true;
    }

    private void skipRegroupDuringBypass(CombatUnits combatUnit) {
        if (combatUnit.getUnitStatus() != UnitStatus.REGROUP || !bypassActive()) {
            return;
        }

        combatUnit.setUnitStatus(UnitStatus.ATTACK);
    }

    private void enemyOpenerResponse() {
        if (gameState.getEnemyOpener() == null) {
            return;
        }

        switch (gameState.getEnemyOpener().getStrategyName()) {
            case CANNONRUSH:
                this.beingAllInned = true;
                break;
            case FOURPOOL:
                this.beingAllInned = true;
                break;
            case GASSTEAL:
                //Not an all in but needs response
                this.beingAllInned = true;
                priorityTarget = gameState.getEnemyOpener().getPriorityEnemyUnit();
                break;
            case DTRUSH:
                break;
        }
    }

    //TODO: move to comsat class
    private void scanInvisibleUnits(CombatUnits combatUnit) {
        if (combatUnit.getUnitType() != UnitType.Terran_Comsat_Station) {
            return;
        }

        if (lastScanFrame == game.getFrameCount()) {
            return;
        }

        if (activeScanNearUnit()) {
            return;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyType() == UnitType.Protoss_Observer) {
                continue;
            }

            if ((enemyUnit.getEnemyUnit().isCloaked() || enemyUnit.getEnemyUnit().isBurrowed()) && enemyUnit.getEnemyUnit().isVisible() && friendlyUnitInRange()) {
                if (combatUnit.getUnit().useTech(TechType.Scanner_Sweep, enemyUnit.getEnemyPosition())) {
                    lastScanFrame = game.getFrameCount();
                }
                return;
            }
        }
    }

    private void scanEnemySiegeTanks(CombatUnits combatUnit) {
        if (combatUnit.getUnitType() != UnitType.Terran_Comsat_Station) {
            return;
        }

        if (game.getFrameCount() - lastScanFrame < 24) {
            return;
        }

        int siegeRange = UnitType.Terran_Siege_Tank_Siege_Mode.groundWeapon().maxRange();

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyType() != UnitType.Terran_Siege_Tank_Siege_Mode) {
                continue;
            }

            Position enemyPosition = enemyUnit.getEnemyPosition();
            if (enemyPosition == null) {
                continue;
            }

            if (enemyUnit.getEnemyUnit().isVisible()) {
                continue;
            }

            if (game.isVisible(enemyPosition.toTilePosition())) {
                enemyUnit.setEnemyPosition(null);
                continue;
            }

            boolean sweepNearby = false;
            for (CombatUnits scanUnit : combatUnits) {
                if (scanUnit.getUnitStatus() != UnitStatus.SCAN || scanUnit.getUnit().getPosition() == null) {
                    continue;
                }

                if (scanUnit.getUnit().getDistance(enemyPosition) <= 300) {
                    sweepNearby = true;
                    break;
                }
            }

            if (sweepNearby) {
                continue;
            }

            boolean unitInRange = false;
            for (CombatUnits friendlyUnit : combatUnits) {
                if (friendlyUnit.getUnitStatus() == UnitStatus.ADDON
                        || friendlyUnit.getUnitStatus() == UnitStatus.SCAN
                        || friendlyUnit.getUnitStatus() == UnitStatus.MINE) {
                    continue;
                }

                if (friendlyUnit.getUnit().getDistance(enemyPosition) <= siegeRange + UnitType.Terran_Siege_Tank_Siege_Mode.dimensionLeft()) {
                    unitInRange = true;
                    break;
                }
            }

            if (!unitInRange) {
                continue;
            }

            if (combatUnit.getUnit().useTech(TechType.Scanner_Sweep, enemyPosition)) {
                lastScanFrame = game.getFrameCount();
            }
            return;
        }
    }

    private boolean activeScanNearUnit() {
        for (CombatUnits scanUnit : combatUnits) {
            if (scanUnit.getUnitStatus() == UnitStatus.SCAN) {
                for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                    if ((enemyUnit.getEnemyUnit().isCloaked() || enemyUnit.getEnemyUnit().isBurrowed()) && enemyUnit.getEnemyUnit().isVisible() && !enemyUnit.getEnemyUnit().isDetected()) {
                        int distance = scanUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition());
                        if (distance <= 300) {
                            return true;
                        }
                    }
                }
            }

            //Give a tolerance just outside of detection range to not waste scans
            if (scanUnit.getUnitType().isDetector()) {
                //Edge case
                if (scanUnit.getUnit().getPosition() == null) {
                    continue;
                }

                for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                    if ((enemyUnit.getEnemyUnit().isCloaked() || enemyUnit.getEnemyUnit().isBurrowed()) && enemyUnit.getEnemyUnit().isVisible()) {
                        if (enemyUnit.getEnemyUnit().getDistance(scanUnit.getUnit().getPosition()) <= scanUnit.getUnitType().sightRange()) {
                            if (scanUnit.getUnitType() == UnitType.Terran_Missile_Turret && enemyUnit.getEnemyUnit().getDistance(scanUnit.getUnit().getPosition()) > 224) {
                                continue;
                            }

                            return true;
                        }

                        if (scanUnit.getUnitType() == UnitType.Terran_Missile_Turret && enemyUnit.getEnemyUnit().getDistance(scanUnit.getUnit().getPosition()) <= 224) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private boolean friendlyUnitInRange() {
        for (CombatUnits friendlyUnit : combatUnits) {
            if (friendlyUnit.getUnitStatus() == UnitStatus.WORKER || friendlyUnit.getUnitStatus() == UnitStatus.BUILDING
            || friendlyUnit.getUnitStatus() == UnitStatus.MINE || friendlyUnit.getUnitStatus() == UnitStatus.SCAN || friendlyUnit.getUnitStatus() == UnitStatus.ADDON) {
                continue;
            }

            if (friendlyUnit.getUnitType() == UnitType.Terran_Medic) {
                continue;
            }

            if (friendlyUnit.getUnit().getPosition() == null) {
                continue;
            }

            for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                if (enemyUnit.getEnemyPosition() == null) {
                    continue;
                }

                if ((friendlyUnit.getUnitType().groundWeapon().maxRange() < 1 && !enemyUnit.getEnemyType().isFlyer())
                        || (friendlyUnit.getUnitType().airWeapon().maxRange() < 1 && enemyUnit.getEnemyType().isFlyer())) {
                    continue;
                }


                if (friendlyUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition()) < friendlyUnit.getUnitType().groundWeapon().maxRange()) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean obstructingBuild(CombatUnits combatUnit) {
        for (Workers worker : gameState.getWorkers()) {
            if (worker.getWorkerStatus() != WorkerStatus.MOVING_TO_BUILD) {
                continue;
            }

            if (overlapsBuildFootprint(combatUnit, worker)) {
                combatUnit.setUnitStatus(UnitStatus.OBSTRUCTING);
                return true;
            }
        }
        return false;
    }

    private boolean overlapsBuildFootprint(CombatUnits combatUnit, Workers worker) {
        Position buildPos = worker.getBuildingPosition();
        UnitType buildType = worker.getBuildType();
        Position unitPos = combatUnit.getUnit().getPosition();
        if (buildPos == null || buildType == null || unitPos == null) {
            return false;
        }

        UnitType unitType = combatUnit.getUnit().getType();
        int left = buildPos.getX() - unitType.dimensionRight();
        int top = buildPos.getY() - unitType.dimensionDown();
        int right = buildPos.getX() + buildType.tileWidth() * 32 + unitType.dimensionLeft();
        int bottom = buildPos.getY() + buildType.tileHeight() * 32 + unitType.dimensionUp();

        return unitPos.getX() >= left && unitPos.getX() <= right && unitPos.getY() >= top && unitPos.getY() <= bottom;
    }

    private void moveFromObstruction(CombatUnits combatUnit) {
        Position buildPos = null;
        for (Workers worker : gameState.getWorkers()) {
            if (worker.getWorkerStatus() != WorkerStatus.MOVING_TO_BUILD) {
                continue;
            }

            if (overlapsBuildFootprint(combatUnit, worker)) {
                buildPos = worker.getBuildingPosition();
            }
        }

        if (buildPos == null) {
            return;
        }

        Position unitPos = combatUnit.getUnit().getPosition();
        int dx = unitPos.getX() - buildPos.getX();
        int dy = unitPos.getY() - buildPos.getY();

        int moveX = unitPos.getX() + (dx * 100 / Math.max(1, unitPos.getApproxDistance(buildPos)));
        int moveY = unitPos.getY() + (dy * 100 / Math.max(1, unitPos.getApproxDistance(buildPos)));

        moveX = Math.min(Math.max(moveX, 0), game.mapWidth() * 32);
        moveY = Math.min(Math.max(moveY, 0), game.mapHeight() * 32);

        combatUnit.getUnit().attack(new Position(moveX, moveY));
    }

    private boolean avoidsSiegedTanks(CombatUnits combatUnit) {
        return combatUnit.getUnitType() == UnitType.Terran_Goliath
                && combatUnit.getUnitStatus() != UnitStatus.ATTACK
                && combatUnit.getUnitStatus() != UnitStatus.SALLYOUT;
    }

    private void siegedTankThreat(CombatUnits combatUnit) {
        if (!avoidsSiegedTanks(combatUnit)) {
            return;
        }

        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyType() != UnitType.Terran_Siege_Tank_Siege_Mode || enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (combatUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition()) >= UnitType.Terran_Siege_Tank_Siege_Mode.groundWeapon().maxRange() + 64) {
                continue;
            }

            combatUnit.setInRangeOfThreat(true);

            if (combatUnit.getUnitStatus() == UnitStatus.RUNBY) {
                combatUnit.setInRunbySquad(false);
                combatUnit.setUnitStatus(UnitStatus.RETREAT);
            }
            else if (combatUnit.getUnitStatus() == UnitStatus.REGROUP) {
                combatUnit.setUnitStatus(UnitStatus.RETREAT);
            }
            return;
        }
    }

    private void avoidThreat(CombatUnits combatUnit) {
        HashSet<EnemyUnits> threats = gameState.getKnownValidThreats();
        if (avoidsSiegedTanks(combatUnit)) {
            threats = new HashSet<>(threats);
            for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
                if (enemyUnit.getEnemyType() == UnitType.Terran_Siege_Tank_Siege_Mode) {
                    threats.add(enemyUnit);
                }
            }
        }

        EnemyUnits closestThreat = ClosestUnit.findClosestEnemyUnit(combatUnit, threats, Integer.MAX_VALUE);
        if (closestThreat == null || closestThreat.getEnemyPosition() == null) {
            return;
        }

        Position unitPos = combatUnit.getUnit().getPosition();
        Position threatPos = closestThreat.getEnemyPosition();

        int dx = unitPos.getX() - threatPos.getX();
        int dy = unitPos.getY() - threatPos.getY();

        int moveX = unitPos.getX() + (dx * 200 / Math.max(1, unitPos.getApproxDistance(threatPos)));
        int moveY = unitPos.getY() + (dy * 200 / Math.max(1, unitPos.getApproxDistance(threatPos)));

        moveX = Math.min(Math.max(moveX, 0), game.mapWidth() * 32);
        moveY = Math.min(Math.max(moveY, 0), game.mapHeight() * 32);

        Position movePos = new Position(moveX, moveY);
        combatUnit.getUnit().move(movePos);
    }

    private void inRangeOfThreat(CombatUnits combatUnit) {
        if (gameState.getKnownValidThreats().isEmpty()) {
            combatUnit.setInRangeOfThreat(false);
            return;
        }

        boolean tankCanSiege = combatUnit instanceof SiegeTank
                && game.self().hasResearched(TechType.Tank_Siege_Mode);
        boolean ignoreStaticDefense = (combatUnit.getUnitStatus() == UnitStatus.ATTACK || combatUnit.getUnitStatus() == UnitStatus.AVOID)
                && (tankCanSiege || (enemyInformation.staticDefenseCount() <= 2 && !combatUnit.hasTankSupport()));

        boolean inRange = false;

        for (EnemyUnits enemyUnit : gameState.getKnownValidThreats()) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            if (ignoreStaticDefense
                    && (enemyUnit.getEnemyType() == UnitType.Zerg_Sunken_Colony
                        || enemyUnit.getEnemyType() == UnitType.Protoss_Photon_Cannon)) {
                continue;
            }

            if (combatUnit.getUnit().isFlying() && !enemyUnit.getEnemyType().airWeapon().targetsAir()) {
                continue;
            }

            if (enemyUnit.getEnemyType() == UnitType.Terran_Bunker && enemyUnit.getEnemyUnit().isCompleted()) {
                if (combatUnit.getUnitType() == UnitType.Terran_Marine) {
                    continue;
                }

                if (combatUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition()) < UnitType.Terran_Marine.groundWeapon().maxRange() + 200) {
                    inRange = true;
                }
                continue;
            }

            if (combatUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition()) < enemyUnit.getEnemyType().groundWeapon().maxRange() + 100) {
                //Check if it's an active threat
                if (enemyUnit.getEnemyType() == UnitType.Zerg_Lurker && !enemyUnit.getEnemyUnit().isBurrowed()) {
                    continue;
                }
                else if (enemyUnit.getEnemyType().isBuilding() && (enemyUnit.getEnemyUnit().isMorphing() || !enemyUnit.getEnemyUnit().isPowered())) {
                    continue;
                }

                inRange = true;
            }
        }

        combatUnit.setInRangeOfThreat(inRange);
    }

    private boolean isDTUndetected(CombatUnits combatUnit) {
        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyType() != UnitType.Protoss_Dark_Templar) {
                continue;
            }
            if (enemyUnit.getEnemyUnit().isDetected()) {
                continue;
            }
            if (enemyUnit == combatUnit.getEnemyUnit()) {
                return true;
            }
            if (enemyUnit.getEnemyPosition() != null
                    && combatUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition()) < 250) {
                return true;
            }
        }
        return false;
    }

    private UnitType typeOfThreat(CombatUnits combatUnit) {
        for (EnemyUnits enemyUnit : gameState.getKnownEnemyUnits()) {
            if (enemyUnit.getEnemyPosition() == null) {
                continue;
            }

            boolean isThreat = (enemyUnit.getEnemyType() == UnitType.Zerg_Lurker && enemyUnit.getEnemyUnit().isBurrowed() && !enemyUnit.getEnemyUnit().isDetected());

            if (!isThreat) {
                continue;
            }

            if (combatUnit.getUnit().getPosition().getApproxDistance(enemyUnit.getEnemyPosition()) < enemyUnit.getEnemyType().groundWeapon().maxRange() + 100) {
                return enemyUnit.getEnemyType();
            }
        }
        return null;
    }

    private boolean hasTankSupport(CombatUnits combatUnit) {
        if (combatUnit.getUnitType() == UnitType.Terran_Marine) {
            Squad squad = squadManager.getSquadOfUnit(combatUnit);
            if (squad != null && squad.siegeTankCount() > 0 
                    && gameState.getEnemyOpener() != null && gameState.getEnemyOpener().getStrategyName() == EnemyStrategyName.FFE) {
                return true;
            }
        }

        if (unitCount.get(UnitType.Terran_Siege_Tank_Tank_Mode) > 0 || unitCount.get(UnitType.Terran_Siege_Tank_Siege_Mode) > 0) {
            ClosestUnit.findClosestFriendlyUnit(combatUnit, combatUnits, UnitType.Terran_Siege_Tank_Tank_Mode);
            if (combatUnit.getFriendlyUnit() != null && combatUnit.getUnit().getDistance(combatUnit.getFriendlyUnit().getUnit()) < 250) {
                return true;
            }

            ClosestUnit.findClosestFriendlyUnit(combatUnit, combatUnits, UnitType.Terran_Siege_Tank_Siege_Mode);
            if (combatUnit.getFriendlyUnit() != null && combatUnit.getUnit().getDistance(combatUnit.getFriendlyUnit().getUnit()) < 250) {
                return true;
            }

            for (CombatUnits unit : combatUnits) {
                if ((unit.getUnitType() == UnitType.Terran_Siege_Tank_Tank_Mode || unit.getUnitType() == UnitType.Terran_Siege_Tank_Siege_Mode)
                        && unit.getEnemyUnit() != null && !unit.isInBase()) {
                    int distanceToEnemy = unit.getUnit().getDistance(unit.getEnemyUnit().getEnemyPosition());
                    if (distanceToEnemy < 300) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean isExistingUnit(Unit unit) {
        for (CombatUnits combatUnit : combatUnits) {
            if (combatUnit.getUnitID() == unit.getID()) {
                return true;
            }
        }
        return false;
    }

    private boolean priorityTargetExists() {
        return gameState.getKnownEnemyUnits().contains(priorityTarget);
    }

    private void liftBuilding(CombatUnits building) {
        if (building.getUnitType() == UnitType.Terran_Science_Facility && scienceFacilityResearchQueued()) {
            return;
        }

        if (gameState.getLiftableBuildings().contains(building.getUnitType())) {
            if (gameState.getEnemyOpener() != null && !gameState.getEnemyOpener().isStrategyDefended()
                    && gameState.getEnemyOpener().overrideBuildingLift()
                    && building.getUnitType().canProduce()) {
                return;
            }

            if (!building.getUnitType().canProduce()) {
                building.setNotNeeded(true);
            }

            if (building.getUnitType() == UnitType.Terran_Engineering_Bay) {
                if (gameState.moveOutConditionsMet()) {
                    building.getUnit().lift();
                    return;
                }

                if (handleWallPassThroughLift(building, gameState.getBuildTiles().getNaturalBunkerEbayPosition())) {
                    return;
                }
            }

            if (building.getUnitType() == UnitType.Terran_Barracks) {
                if (gameState.getProductionQueue().stream().anyMatch(pi -> pi.getUnitType() == UnitType.Terran_Marine)) {
                    return;
                }

                BuildPivot pivot = gameState.getSelectedPivot();
                if (pivot != null && pivot.isRushActive() && pivot.getRushUnitTypes().contains(UnitType.Terran_Marine)) {
                    return;
                }

                if (pivot != null && pivot.isNaturalDepotKilled() && gameState.moveOutConditionsMet()
                        && new Time(game.getFrameCount()).lessThanOrEqual(new Time(6, 30))) {
                    return;
                }

                if (gameState.moveOutConditionsMet()) {
                    building.getUnit().lift();
                    return;
                }

                if (combatUnits.stream().noneMatch(cu -> cu.getUnitType() == UnitType.Terran_Factory)) {
                    return;
                }

                // Don't lift if cannot build goliaths and air threats are seen
                if (!building.notNeeded()
                    && gameState.getKnownEnemyTechUnits().stream().anyMatch(EnemyTechUnits::isFlyer)
                    && gameState.getUnitTypeCount().getOrDefault(UnitType.Terran_Armory, 0) == 0
                    && combatUnits.stream().anyMatch(cu -> cu.getUnitType() == UnitType.Terran_Goliath)) {
                        return;
                    }

                if ((mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural())
                        && handleWallPassThroughLift(building, gameState.getBuildTiles().getNaturalBunkerBarracksPosition())) {
                    return;
                }
            }

            building.setNotNeeded(true);
            building.getUnit().lift();
        }
    }

    private void landBuilding(CombatUnits building) {
        if (handleWallRecoveryLand(building)) {
            return;
        }

        TilePosition landTile = building.getUnit().getInitialTilePosition();
        TilePosition wallTile = gameState.getBuildTiles().getNaturalBunkerBarracksPosition();

        if (building.getUnitType() == UnitType.Terran_Barracks
                && gameState.getEnemyRace() == Race.Protoss
                && (mapInfo.isNaturalOwned() || mapInfo.hasBunkerInNatural())
                && wallTile != null) {
            landTile = wallTile;
        }

        if (building.getUnitType() == UnitType.Terran_Barracks
                && building.getUnit().isLifted()
                && gameState.getProductionQueue().stream().anyMatch(pi -> pi.getUnitType() == UnitType.Terran_Marine)) {
            building.setNotNeeded(false);
            building.getUnit().land(landTile);
            return;
        }

        if (building.getUnitType() == UnitType.Terran_Science_Facility && landTile != null && scienceFacilityResearchQueued()) {
            building.setNotNeeded(false);
            building.getUnit().land(landTile);
            return;
        }

        if (building.notNeeded()) {
            return;
        }

        if (!gameState.getLiftableBuildings().contains(building.getUnitType())) {
            return;
        }

        if (gameState.moveOutConditionsMet()) {
            return;
        }

        if (gameState.getEnemyOpener() != null
                && gameState.getEnemyOpener().overrideBuildingLift()
                && !gameState.getEnemyOpener().isStrategyDefended()) {
            building.getUnit().land(landTile);
        }

        if (gameState.getKnownEnemyTechUnits().stream().anyMatch(EnemyTechUnits::isFlyer) &&
                building.getUnitType() == UnitType.Terran_Barracks && gameState.getUnitTypeCount().get(UnitType.Terran_Armory) == 0) {
            building.getUnit().land(landTile);
        }
    }

    private boolean scienceFacilityResearchQueued() {
        for (PlannedItem pi : gameState.getProductionQueue()) {
            UnitType researchBuilding = null;

            if (pi.getUpgradeType() != null) {
                researchBuilding = pi.getUpgradeType().whatUpgrades();
            }
            else if (pi.getTechUpgrade() != null) {
                researchBuilding = pi.getTechUpgrade().whatResearches();
            }

            if (researchBuilding == UnitType.Terran_Science_Facility
                    || researchBuilding == UnitType.Terran_Covert_Ops
                    || researchBuilding == UnitType.Terran_Physics_Lab) {
                return true;
            }
        }
        return false;
    }

    private boolean handleWallPassThroughLift(CombatUnits building, TilePosition wallTile) {
        if (wallTile == null) {
            return false;
        }
        if (building.getUnit().getTilePosition().getX() != wallTile.getX()
                || building.getUnit().getTilePosition().getY() != wallTile.getY()) {
            return false;
        }
        if (enemyWithinRangeOfWall(building, 256)) {
            return true;
        }
        if (friendlyPassingThroughWall(building, 152)) {
            ((Building) building).setInWall(false);
            building.getUnit().lift();
        }
        return true;
    }

    private boolean handleWallRecoveryLand(CombatUnits building) {
        if (gameState.moveOutConditionsMet()) {
            return false;
        }
        if (!building.getUnit().isLifted()) {
            return false;
        }
        TilePosition wallTile = null;
        if (building.getUnitType() == UnitType.Terran_Engineering_Bay) {
            wallTile = gameState.getBuildTiles().getNaturalBunkerEbayPosition();
        }
        else if (building.getUnitType() == UnitType.Terran_Barracks) {
            wallTile = gameState.getBuildTiles().getNaturalBunkerBarracksPosition();
        }
        if (wallTile == null) {
            return false;
        }

        if (building.getUnitType() == UnitType.Terran_Barracks) {
            if (gameState.getEnemyRace() != Race.Protoss
                    || (!mapInfo.isNaturalOwned() && !mapInfo.hasBunkerInNatural())) {
                return false;
            }

            boolean enemyBuildingInNatural = gameState.getKnownEnemyUnits().stream()
                    .anyMatch(eu -> eu.getEnemyType().isBuilding()
                            && mapInfo.getNaturalTiles().contains(eu.getEnemyTilePosition()));

            if (enemyBuildingInNatural || (gameState.isEnemyInNatural() && !mapInfo.hasBunkerInNatural())) {
                return false;
            }

            if (!enemyWithinRangeOfWall(building, 256)
                    && gameState.getProductionQueue().stream().noneMatch(pi -> pi.getUnitType() == UnitType.Terran_Marine)) {
                Position hoverPos = new Position(
                        wallTile.getX() * 32 + building.getUnitType().tileWidth() * 16,
                        wallTile.getY() * 32 + building.getUnitType().tileHeight() * 16 - 32);
                if (building.getUnit().getPosition().getDistance(hoverPos) > 16) {
                    building.getUnit().move(hoverPos);
                }
                return true;
            }
            building.setNotNeeded(false);
            building.getUnit().land(wallTile);
            return true;
        }

        TilePosition initial = building.getUnit().getInitialTilePosition();
        if (initial == null || initial.getX() != wallTile.getX() || initial.getY() != wallTile.getY()) {
            return false;
        }

        if (enemyWithinRangeOfWall(building, 256)) {
            return true;
        }
        if (friendlyPassingThroughWall(building, 64)) {
            return true;
        }
        building.setNotNeeded(false);
        building.getUnit().land(wallTile);
        return true;
    }

    private boolean floatEbayToThirdChoke(CombatUnits combatUnit) {
        if (gameState.getEnemyRace() != Race.Terran) {
            return false;
        }

        if (!combatUnit.getUnit().isLifted() || !combatUnit.notNeeded()) {
            return false;
        }

        if (!thirdBaseTaken()) {
            return false;
        }

        return floatPastOutsideNaturalChoke(combatUnit, mapInfo.getOutsideNaturalChoke(), 178);
    }

    private boolean thirdBaseTaken() {
        Base naturalBase = mapInfo.getNaturalBase();
        Base startingBase = mapInfo.getStartingBase();
        if (naturalBase == null || startingBase == null) {
            return false;
        }

        for (Base owned : mapInfo.getOwnedBases()) {
            if (owned != null && owned != startingBase && owned != naturalBase) {
                return true;
            }
        }

        return false;
    }

    private boolean floatPastOutsideNaturalChoke(CombatUnits combatUnit, ChokePoint targetChoke, int distance) {
        Base naturalBase = mapInfo.getNaturalBase();
        if (combatUnit.getUnit().isUnderAttack() && naturalBase != null && naturalBase.getCenter() != null) {
            combatUnit.getUnit().move(naturalBase.getCenter());
            return true;
        }

        Area outsideArea = mapInfo.getOutsideNaturalArea();
        if (outsideArea == null || outsideArea.getTop() == null) {
            return false;
        }

        if (targetChoke == null || targetChoke.getCenter() == null) {
            return false;
        }

        Position chokeCenter = targetChoke.getCenter();
        Position anchor = outsideArea.getTop();
        double dx = chokeCenter.getX() - anchor.getX();
        double dy = chokeCenter.getY() - anchor.getY();
        double length = Math.sqrt(dx * dx + dy * dy);
        if (length == 0) {
            return false;
        }

        int targetX = Math.min(Math.max((int) (chokeCenter.getX() + (dx / length) * distance), 0), game.mapWidth() * 32 - 1);
        int targetY = Math.min(Math.max((int) (chokeCenter.getY() + (dy / length) * distance), 0), game.mapHeight() * 32 - 1);
        Position target = new Position(targetX, targetY);

        if (combatUnit.getUnit().getPosition().getDistance(target) > 16) {
            combatUnit.getUnit().move(target);
        }

        return true;
    }

    private ChokePoint barracksOutsideChoke() {
        ChokePoint ebayChoke = mapInfo.getOutsideNaturalChoke();
        Area outsideArea = mapInfo.getOutsideNaturalArea();
        Base startingBase = mapInfo.getStartingBase();
        Base naturalBase = mapInfo.getNaturalBase();
        if (outsideArea == null || startingBase == null || naturalBase == null) {
            return ebayChoke;
        }

        Position mapCenter = new Position(game.mapWidth() * 16, game.mapHeight() * 16);
        ChokePoint bestChoke = null;
        int closestDistance = Integer.MAX_VALUE;

        for (ChokePoint choke : outsideArea.getChokes()) {
            if (choke == null || choke == ebayChoke || choke == mapInfo.getSecondaryNaturalChoke() || choke.getCenter() == null) {
                continue;
            }

            Area farArea = choke.getOtherArea(outsideArea);
            if (farArea == null || farArea == startingBase.getArea() || farArea == naturalBase.getArea()) {
                continue;
            }

            int distanceToCenter = choke.getCenter().getApproxDistance(mapCenter);
            if (distanceToCenter < closestDistance) {
                closestDistance = distanceToCenter;
                bestChoke = choke;
            }
        }

        if (bestChoke == null) {
            return ebayChoke;
        }

        return bestChoke;
    }

    private boolean floatBarracksForTankVision(CombatUnits combatUnit) {
        if (gameState.getEnemyRace() != Race.Terran) {
            return false;
        }

        if (!combatUnit.getUnit().isLifted() || !combatUnit.notNeeded()) {
            return false;
        }

        if (thirdBaseTaken() && floatPastOutsideNaturalChoke(combatUnit, barracksOutsideChoke(), 178)) {
            return true;
        }

        Base startingBase = mapInfo.getStartingBase();
        Position edge = mapInfo.getMainEdgeTowardCenter();
        if (startingBase == null || startingBase.getCenter() == null || edge == null) {
            return false;
        }

        if (combatUnit.getUnit().isUnderAttack()) {
            combatUnit.getUnit().move(startingBase.getCenter());
            return true;
        }

        double dx = game.mapWidth() * 16 - edge.getX();
        double dy = game.mapHeight() * 16 - edge.getY();
        double length = Math.sqrt(dx * dx + dy * dy);
        if (length == 0) {
            return false;
        }

        int targetX = Math.min(Math.max((int) (edge.getX() + (dx / length) * 250), 0), game.mapWidth() * 32 - 1);
        int targetY = Math.min(Math.max((int) (edge.getY() + (dy / length) * 250), 0), game.mapHeight() * 32 - 1);
        Position target = new Position(targetX, targetY);

        if (combatUnit.getUnit().getPosition().getDistance(target) > 16) {
            combatUnit.getUnit().move(target);
        }

        return true;
    }

    private boolean enemyWithinRangeOfWall(CombatUnits building, int range) {
        return gameState.getKnownEnemyUnits().stream()
                .anyMatch(eu -> eu.getEnemyPosition() != null
                        && eu.getEnemyPosition().getDistance(building.getUnit().getPosition()) < range);
    }

    private boolean friendlyPassingThroughWall(CombatUnits building, int range) {
        boolean combatUnitNear = combatUnits.stream().anyMatch(cu -> {
            UnitStatus s = cu.getUnitStatus();
            if (s != UnitStatus.POKE && s != UnitStatus.RETREAT
                    && s != UnitStatus.ATTACK && s != UnitStatus.REGROUP) {
                return false;
            }
            return cu.getUnit().getDistance(building.getUnit().getPosition()) < range;
        });

        if (combatUnitNear) {
            return true;
        }

        return gameState.getWorkers().stream().anyMatch(w -> {
            WorkerStatus ws = w.getWorkerStatus();
            if (ws != WorkerStatus.MINERALS && ws != WorkerStatus.MOVING_TO_BUILD) {
                return false;
            }
            return w.getUnit().getDistance(building.getUnit().getPosition()) < range;
        });
    }

    public int naturalBunkerLeashRange() {
        if (mapInfo.hasBunkerInNatural() && mapInfo.getNaturalBase() != null && bunker != null) {
            return bunker.getDistance(mapInfo.getNaturalBase().getCenter()) + 32;
        }
        return -1;
    }

    public void onUnitComplete(Unit unit) {
        if (unit.getType() == UnitType.Terran_Bunker) {
            if (bunker != null && bunker.exists() && gameState.getBuildTiles().isBunkerPair(bunker.getTilePosition(), unit.getTilePosition())) {
                secondBunker = unit;
                return;
            }

            if (bunker != null) {
                bunker.unloadAll();
            }
            if (secondBunker != null) {
                secondBunker.unloadAll();
                secondBunker = null;
            }
            bunker = unit;
            return;
        }

        if (unit.getType() == UnitType.Terran_Comsat_Station) {
            CombatUnits combatUnit = combatUnitCreator.createCombatUnit(unit);
            combatUnits.add(combatUnit);
            return;
        }
        else if (unit.getType() == UnitType.Spell_Scanner_Sweep) {
            CombatUnits combatUnit = combatUnitCreator.createCombatUnit(unit);
            combatUnits.add(combatUnit);
            return;
        }

        if (isExistingUnit(unit)) {
            return;
        }

        if (unit.getType().isBuilding()) {
            if (!unit.canLift() && unit.getType() != UnitType.Terran_Missile_Turret) {
                return;
            }

            CombatUnits combatUnit;

            if (UnitType.Terran_Missile_Turret == unit.getType()) {
                combatUnit = combatUnitCreator.createCombatUnit(unit, UnitStatus.BUILDING);
                combatUnit = new CombatUnits(game, unit, UnitStatus.BUILDING);
            } 
            else {
                combatUnit = combatUnitCreator.createCombatUnit(unit, UnitStatus.LIFTABLE);
            }


            combatUnits.add(combatUnit);
            return;
        }

        CombatUnits combatUnit = combatUnitCreator.createCombatUnit(unit);
        combatUnits.add(combatUnit);

        if (!unit.getType().isWorker() && !unit.getType().isBuilding()) {
            squadManager.onUnitComplete(combatUnit);
        }
    }

    public void onUnitDestroy(Unit unit) {
        if (unit.getType() == UnitType.Terran_Bunker) {
            if (secondBunker != null && secondBunker.getID() == unit.getID()) {
                secondBunker = null;
                return;
            }

            if (bunker != null && bunker.getID() != unit.getID()) {
                return;
            }

            bunker = null;

            for (Unit u : game.self().getUnits()) {
                if (u.getType() == UnitType.Terran_Bunker && u.isCompleted() && u.getID() != unit.getID()) {
                    this.bunker = u;
                    break;
                }
            }

            if (bunker != null && secondBunker != null && bunker.getID() == secondBunker.getID()) {
                secondBunker = null;
            }
            return;
        }

        Iterator<CombatUnits> iterator = combatUnits.iterator();
        while (iterator.hasNext()) {
            CombatUnits combatUnit = iterator.next();
            if (combatUnit.getUnitID() == unit.getID()) {
                if (combatUnit.getUnitStatus() == UnitStatus.LOAD) {
                    bunkerLoad--;
                }

                if (combatUnit.getUnitStatus() == UnitStatus.SCOUT) {
                    unassignScout(combatUnit);
                }

                for (Base base : claimedVultureBases.keySet()) {
                    if (claimedVultureBases.get(base).getUnitID() == combatUnit.getUnitID()) {
                        claimedVultureBases.remove(base);
                        break;
                    }
                }

                if (combatUnit instanceof SiegeTank) {
                    mapInfo.removeClaimedSiegeTile(((SiegeTank) combatUnit).getSiegeTile());
                }

                iterator.remove();
                squadManager.onUnitDestroy(combatUnit);
                break;
            }
        }
    }
}