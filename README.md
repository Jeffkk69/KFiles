# Nimbus Weather

A Pixel-Weather-style app built with Capacitor. All data is open and needs **no API keys**.

## Get the APK (GitHub)

1. Create a new GitHub repo and push this folder to the `main` branch.
2. Open the **Actions** tab, then **Build APK**. It runs on every push (or press **Run workflow**).
3. When it finishes (about 5 minutes), open the run and download the **nimbus-weather-apk** artifact.
4. Unzip it, copy `app-debug.apk` to your phone and install it (allow "install unknown apps" if asked).

Tip: push a tag like `v1.0.0` and the APK is also attached to a GitHub Release.

## Features

- Animated sky that changes with conditions and time of day (clear, clouds, rain, snow, fog, thunderstorm, dawn, dusk, night, stars, moon)
- Current conditions, feels like, high/low, and a plain-language summary
- Next-2-hours precipitation ("Rain starting in about 30 min")
- 48-hour forecast with temperature curve and precipitation chance
- 10-day forecast with temperature range bars (tap a day for details)
- Radar map with animation and 30-minute outlook (expands to full screen)
- Air quality (US or European AQI), pollutants, and pollen (where available)
- UV index with sun-protection window, wind compass and gusts, humidity, dew point, pressure trend, visibility, cloud cover, precipitation totals
- Sunrise/sunset arc and moon phase
- Severe weather alerts (US, National Weather Service)
- Multiple saved places, search, GPS location, swipe to switch places, pull down to refresh
- Notifications: morning forecast, rain heads-up, severe alerts
- Units: temperature, wind, precipitation, pressure, distance, 12/24-hour
- Works offline with the last saved forecast

## Data sources (no keys)

| Data | Source |
|---|---|
| Forecast, nowcast, air quality, pollen, place search | Open-Meteo (CC BY 4.0, free for non-commercial use) |
| Radar | RainViewer |
| Map tiles, reverse geocoding | OpenStreetMap |
| US alerts | National Weather Service |

## Not included

- Home-screen widget (needs native Kotlin code).
- Alerts outside the US, and pollen outside Europe (the free sources don't cover them).
- Notifications are scheduled when the app refreshes; Android can't fetch weather in the background from a plain Capacitor app.

## Try it in a browser

```
npm install
npm run serve      # http://localhost:8080
```

## Customize

- App name / id: `capacitor.config.json`
- Icon and splash: replace the PNGs in `assets/` (the build regenerates all sizes)
- Everything else lives in `src/index.html`
