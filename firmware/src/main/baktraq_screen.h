#ifndef BAKTRAQ_SCREEN_H
#define BAKTRAQ_SCREEN_H

// The baktraq look of the gadget's screen, drawn over the base firmware's own screens.
//
//   Idle:       black, the baktraq icon in the middle, one quiet line under it when there is something to say.
//   Recording:  a red frame that breathes, the icon small at the top, the running time large, and one line that
//               says where the audio is going.
//   Loop:       the same in amber, breathing slowly, with LOOP in the line.
//   Set-up:     the icon, "Wi-Fi set-up", and the name of the gadget's own network to join from a phone.
//   Hidden:     the base firmware's screens show (talking to an assistant, updating).
//
// Every call is safe from any task and before the screen exists.

#include <cstdint>
#include <string>
#include <vector>

class Display;
struct _lv_obj_t;
struct _lv_timer_t;

class BaktraqScreen {
public:
    enum class Where { kConnecting, kSending, kOnGadget };

    static BaktraqScreen& GetInstance() {
        static BaktraqScreen instance;
        return instance;
    }

    void Attach(Display* display);                        // once, after the display's own SetupUI()
    void ShowLogo(const char* line, const char* corner);  // idle look; either text may be ""
    void ShowRecording(int seconds, Where where);
    void ShowLoop(int seconds, Where where);              // like recording, in amber, and it says LOOP
    void SetDark(bool dark);                              // the backlight is off: nothing needs to move
    // Wi-Fi set-up. Null keeps what was said before, so the look can be shown before the name is known.
    void ShowSetup(const char* hotspot, const char* address);
    void Hide();
    void Toast(const char* text, int duration_ms);        // a short message over the bottom line
    // For bench testing: what the baktraq layer draws right now, as 16-bit pixels (RGB565), row by row.
    bool Snapshot(std::vector<uint8_t>& pixels, int& width, int& height);

private:
    enum class Look { kHidden, kLogo, kRecording, kSetup };
    BaktraqScreen() = default;
    void Apply(Look look);
    void Tick();

    Display* display_ = nullptr;
    Look look_ = Look::kHidden;
    _lv_obj_t* root_ = nullptr;
    _lv_obj_t* frame_[4] = {nullptr, nullptr, nullptr, nullptr};
    _lv_obj_t* logo_big_ = nullptr;
    _lv_obj_t* logo_small_ = nullptr;
    _lv_obj_t* timer_ = nullptr;
    _lv_obj_t* line_ = nullptr;
    _lv_obj_t* corner_ = nullptr;
    _lv_obj_t* toast_ = nullptr;
    _lv_obj_t* setup_title_ = nullptr;
    _lv_obj_t* setup_hint_ = nullptr;
    _lv_obj_t* setup_name_ = nullptr;
    std::string setup_address_;
    _lv_timer_t* tick_ = nullptr;
    int phase_ms_ = 0;
    int toast_left_ms_ = 0;
    bool loop_ = false;
    bool dark_ = false;
    void ShowRunning(int seconds, Where where, bool loop);
    std::string shown_time_;
};

#endif  // BAKTRAQ_SCREEN_H
