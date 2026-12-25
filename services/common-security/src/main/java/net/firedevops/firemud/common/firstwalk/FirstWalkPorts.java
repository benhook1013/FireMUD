package net.firedevops.firemud.common.firstwalk;

/**
 * Fixed private listener ports of the playable-dev first walk; the installer uses the same table.
 */
public final class FirstWalkPorts {
  public static final int WORLD_AUTHORING = 17610;
  public static final int WORLD_LAUNCH = 17611;
  public static final int WORLD_READ = 17612;
  public static final int WORLD_PLAYER = 17613;
  public static final int WORLD_LOOK = 17614;
  public static final int WORLD_OPERATOR = 17619;
  public static final int GAME_DESIGN_TENANT_CREATION = 17620;
  public static final int GAME_DESIGN_INITIAL_DRAFT = 17621;
  public static final int GAME_DESIGN_SOURCE_DELIVERY = 17622;
  public static final int GAME_DESIGN_SOURCE_READ = 17623;
  public static final int GAME_DESIGN_REVIEWED_DRAFT = 17624;
  public static final int GAME_DESIGN_PUBLICATION = 17625;
  public static final int GAME_DESIGN_LAUNCH_READ = 17626;
  public static final int ENTITY_PUBLICATION = 17630;
  public static final int ENTITY_ASSIGNMENT = 17631;
  public static final int ENTITY_LOOK = 17632;
  public static final int AUTOMATION_PUBLICATION = 17640;
  public static final int GAME_LOGIC_PUBLICATION = 17650;
  public static final int GAME_LOGIC_LOOK = 17651;
  public static final int ACCOUNT_DRAFT_ORDER = 17660;
  public static final int ACCOUNT_PUBLICATION = 17661;
  public static final int ACCOUNT_LAUNCH_PROTECTION = 17662;
  public static final int ACCOUNT_TENANT_AUTHORIZATION = 17664;
  public static final int ACCOUNT_OPERATOR_CUSTODY = 17665;
  public static final int ACCOUNT_OPERATOR = 17669;
  public static final int GAME_SESSION_LAUNCH_READ = 17670;
  public static final int GAME_SESSION_MOVEMENT_DISPATCH = 17671;
  public static final int GAME_SESSION_ROSTER_READ = 17672;
  public static final int GAME_SESSION_ASSIGNMENT_SOURCE = 17673;

  /** Loopback only, like every operator port. */
  public static final int GAME_SESSION_ASSIGNMENT_OPERATOR = 17678;

  public static final int GAME_SESSION_OPERATOR = 17679;

  /** Loopback only: reopens browser admission after a Redis quarantine. */
  public static final int GATEWAY_OPERATOR = 17689;

  private FirstWalkPorts() {}
}
