// The in-game launcher's service (moho/app/OnlineLauncher.h) for the Android client build, which has none, in place
// of OnlineLauncher.cpp and the launcher's library and updates (CMakeLists.txt leaves them out).
//
// On Android FAF's sign-in, its lobby, the vault and the game files' downloads are the FAF client's, an app of its
// own that starts this one (LaunchGameActivity). The launcher's service needs faf_online, which is not built here,
// and FAF's sign-in needs faf-uid's real build, which this build does not have. The app starts the game with
// /nolauncher (GameStart.java), so FAF's main menu shows; without the service's Lua functions (FafOnline_*) the
// launcher's Lua would only show itself offline anyway. What the engine calls of the service does nothing here, and
// quitting a game quits.

#include "moho/app/OnlineLauncher.h"

namespace moho
{
  void ONLINE_Frame() {}

  bool ONLINE_ReturnToLauncherInsteadOfQuitting()
  {
    return false;
  }

  void ONLINE_Shutdown() {}
} // namespace moho
