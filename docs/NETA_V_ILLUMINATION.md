# Neta V: Car Headlight Signal

Select **Car Headlight Signal (ILL+)** in the Android Auto night mode and app theme settings to follow the vehicle illumination signal. DiAuto monitors MainUI's `forfan_light_state` property every 500 ms while the corresponding mode is active. `on` requests dark mode and `off` requests light mode. Unknown values retain the last known state.

On the tested Neta V, manually switching the low beams on and returning the switch to AUTO during daylight produced `on` and `off` respectively, with matching Android Auto night-mode updates in the app log. Automatic activation at night has not yet been tested. ILL+ may also respond to position lights.

The DiAuto palette uses light colors in `values/diauto.xml` and dark colors in `values-night/diauto.xml`. The previous fixed dark palette made DiAuto screens appear dark even when the app theme was set to day mode.
