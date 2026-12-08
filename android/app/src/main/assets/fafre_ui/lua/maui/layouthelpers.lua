
-- The UI package (android/TOUCH_UI.md): FAF's front end needs its 768 lines, and its UI scale above 100 % loses the lower part.
-- The front end stays at a factor of 1, and a session sets its own (fafre/scale.lua), in which the option has its say.
do
    local ok, problem = pcall(function()
        pixelScaleFactor = 1
        if GetPixelScaleFactor() ~= 1 then
            error('FAF has its factor elsewhere now')
        end
    end)
    if not ok then
        WARN('fafre_ui: maui/layouthelpers.lua: ' .. tostring(problem))
    end
end

-- The engine's interface scale (/fafengine/modules/lua/ui/uiscale.lua), whose hook of this file comes after this one, applies
-- the UI scale at once and starts it from the display's scale. A phone's display scale is its density, which put FAF's front end
-- at 1.75. Here the interface starts at 1 in every Lua state, as above, and follows no display; a chosen UI scale is the next
-- game's HUD's (fafre/scale.lua), and the options' hook (ui/dialogs/options.lua) leaves "Match display scale" out. Whatever
-- the profile's ui_scale_auto holds then does nothing.
do
    local ok, problem = pcall(function()
        local UiScale = import('/fafengine/modules/lua/ui/uiscale.lua')
        UiScale.StartupScale = function()
            return 1
        end
        -- The options screen saves the chosen UI scale, which the next game's HUD reads as it starts.
        UiScale.OnChosen = function(scale)
        end
        UiScale.OnFollowChosen = function(follow)
        end
        UiScale.OnDisplayScaleChanged = function(display)
        end
    end)
    if not ok then
        WARN('fafre_ui: maui/layouthelpers.lua, the engine\'s UI scale: ' .. tostring(problem))
    end
end
