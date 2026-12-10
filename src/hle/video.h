#pragma once

namespace dsr::video {
// Platform layer: the surface the game renders into (ANativeWindow* on Android). May change when the
// app is paused/resumed; the NVN backend re-reads it when (re)creating the swapchain.
void SetNativeWindow(void* window);
void* GetNativeWindow();

// The second screen of a dual-screen handheld (AYN Thor...): a window of its own, made by the Java side (a
// Presentation) and set here (null: none). The renderer shows the second-screen HUD in it (see hud2 in hud_layout.h).
// The renderer says which window it holds (NoteSecondaryWindowUsed): the Java side must not let a window go while
// SecondaryWindowInUse says the renderer still draws to it.
void SetSecondaryWindow(void* window);
void* GetSecondaryWindow();
void NoteSecondaryWindowUsed(void* window);
bool SecondaryWindowInUse(void* window);
}  // namespace dsr::video
