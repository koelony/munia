//! Keep the transparent area around a selection review click-through while it animates.
#[cfg(not(target_os = "windows"))]
use std::{sync::Mutex, time::Duration};
#[cfg(not(target_os = "windows"))]
use tauri::Manager;
use tauri::WebviewWindow;

#[cfg(not(target_os = "windows"))]
#[derive(Default)]
pub struct CopyPillHitTest(Mutex<HitTest>);

#[cfg(not(target_os = "windows"))]
#[derive(Default)]
struct HitTest {
    rect: Option<[f64; 4]>,
    tracking: bool,
}

#[cfg(not(target_os = "windows"))]
impl HitTest {
    fn finish_if_dismissed(&mut self, passing: bool, restore: impl FnOnce() -> bool) -> bool {
        if self.rect.is_some() || (passing && !restore()) {
            return false;
        }
        self.tracking = false;
        true
    }
}

#[cfg(not(target_os = "windows"))]
fn contains_cursor(
    [x, y, width, height]: [f64; 4],
    origin: tauri::PhysicalPosition<i32>,
    window_scale: f64,
    cursor: tauri::PhysicalPosition<f64>,
    cursor_scale: f64,
) -> bool {
    let origin = origin.to_logical::<f64>(window_scale);
    let cursor = cursor.to_logical::<f64>(cursor_scale);
    let local_x = cursor.x - origin.x;
    let local_y = cursor.y - origin.y;
    local_x >= x && local_x < x + width && local_y >= y && local_y < y + height
}

#[cfg(not(target_os = "windows"))]
fn cursor_hit(window: &WebviewWindow, rect: [f64; 4]) -> Option<(bool, f64, f64)> {
    let origin = window.outer_position().ok()?;
    let cursor = window.cursor_position().ok()?;
    let window_scale = window.scale_factor().ok()?;
    // Tao on macOS scales the global pointer with the primary display's factor.
    #[cfg(target_os = "macos")]
    let cursor_scale = window.primary_monitor().ok()??.scale_factor();
    #[cfg(not(target_os = "macos"))]
    let cursor_scale = window_scale;
    Some((
        contains_cursor(rect, origin, window_scale, cursor, cursor_scale),
        cursor_scale,
        window_scale,
    ))
}

#[tauri::command]
pub fn set_copy_pill_hit_rect(window: WebviewWindow, rect: Option<[f64; 4]>) {
    if window.label() != "capsule"
        || rect.is_some_and(|rect| rect.iter().any(|value| !value.is_finite()))
    {
        return;
    }
    #[cfg(target_os = "windows")]
    crate::overlay_window::restrict_window_region(&window, rect);
    #[cfg(not(target_os = "windows"))]
    track_cursor(window, rect);
}

#[cfg(not(target_os = "windows"))]
fn track_cursor(window: WebviewWindow, rect: Option<[f64; 4]>) {
    let shared = window.state::<CopyPillHitTest>();
    {
        let mut state = shared.0.lock().unwrap_or_else(|error| error.into_inner());
        state.rect = rect;
        if rect.is_none() || state.tracking {
            return;
        }
        state.tracking = true;
    }

    std::thread::spawn(move || {
        let shared = window.state::<CopyPillHitTest>();
        let mut passing = false;
        let mut last_observation = None;
        loop {
            let rect = {
                let mut state = shared.0.lock().unwrap_or_else(|error| error.into_inner());
                if state
                    .finish_if_dismissed(passing, || window.set_ignore_cursor_events(false).is_ok())
                {
                    if passing {
                        tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET, ignore_mouse = false, "Capsule review released mouse");
                    }
                    break;
                }
                state.rect
            };
            let hit = rect.and_then(|rect| cursor_hit(&window, rect));
            if let Some((inside, _, _)) = hit {
                if inside == passing && window.set_ignore_cursor_events(!inside).is_ok() {
                    if !inside {
                        crate::overlay_window::clear_web_hover(&window);
                    }
                    passing = !inside;
                }
            }
            let observation = (hit, passing);
            if last_observation != Some(observation) {
                let (inside, cursor_scale, window_scale) = match hit {
                    Some((inside, cursor, window)) => (Some(inside), Some(cursor), Some(window)),
                    None => (None, None, None),
                };
                tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET,
                    at_ms = crate::capsule_diagnostics::elapsed_ms(),
                    ?inside,
                    ?cursor_scale,
                    ?window_scale,
                    ignore_mouse = passing,
                    "Capsule review hit test"
                );
                last_observation = Some(observation);
            }
            std::thread::sleep(Duration::from_millis(16));
        }
    });
}

#[cfg(all(test, not(target_os = "windows")))]
mod tests {
    use super::*;
    use tauri::LogicalPosition;

    #[test]
    fn hit_test_uses_each_coordinate_source_scale() {
        let rect = [20.0, 30.0, 100.0, 50.0];
        for (primary_scale, window_scale) in [(1.0, 1.0), (2.0, 2.0), (1.0, 2.0), (2.0, 1.0)] {
            for (x, y) in [(1450.0, 230.0), (-1920.0, -1080.0)] {
                let origin = LogicalPosition::new(x, y).to_physical(window_scale);
                for (dx, dy, inside) in [
                    (20.0, 30.0, true),
                    (119.0, 79.0, true),
                    (19.0, 40.0, false),
                    (50.0, 80.0, false),
                    (120.0, 45.0, false),
                ] {
                    let cursor = LogicalPosition::new(x + dx, y + dy).to_physical(primary_scale);
                    assert_eq!(
                        contains_cursor(rect, origin, window_scale, cursor, primary_scale),
                        inside
                    );
                }
            }
        }
    }

    #[test]
    fn dismissal_restores_mouse_events_before_tracking_stops() {
        let mut state = HitTest {
            tracking: true,
            rect: None,
        };
        assert!(!state.finish_if_dismissed(true, || false));
        assert!(state.tracking);
        let mut restored = false;
        assert!(state.finish_if_dismissed(true, || {
            restored = true;
            true
        }));
        assert!(restored);
        assert!(!state.tracking);
    }
}
