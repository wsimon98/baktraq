#include "baktraq_screen.h"

#include <cstdio>
#include <cstring>
#include <initializer_list>

#include <lvgl.h>

#include "display.h"

LV_IMAGE_DECLARE(baktraq_logo_big);
LV_IMAGE_DECLARE(baktraq_logo_small);
LV_FONT_DECLARE(lv_font_montserrat_28);
LV_FONT_DECLARE(lv_font_montserrat_14);

namespace {
constexpr uint32_t kRed = 0xFF5148;      // the icon's record dot
constexpr uint32_t kWhite = 0xFFFFFF;
constexpr uint32_t kQuiet = 0x8A90A6;    // text that should not shout
constexpr uint32_t kAmber = 0xFFB84D;    // "kept on the gadget": worth a second look, not an error
constexpr int kFrame = 4;                // thickness of the recording frame
constexpr int kTickMs = 100;
constexpr int kBreathMs = 1800;          // one breath of the frame, out and in

void Show(lv_obj_t* obj, bool on) {
    if (obj == nullptr) {
        return;
    }
    if (on) {
        lv_obj_remove_flag(obj, LV_OBJ_FLAG_HIDDEN);
    } else {
        lv_obj_add_flag(obj, LV_OBJ_FLAG_HIDDEN);
    }
}

lv_obj_t* Label(lv_obj_t* parent, const lv_font_t* font, uint32_t color) {
    lv_obj_t* label = lv_label_create(parent);
    lv_obj_set_style_text_font(label, font, 0);
    lv_obj_set_style_text_color(label, lv_color_hex(color), 0);
    lv_obj_set_style_text_align(label, LV_TEXT_ALIGN_CENTER, 0);
    lv_label_set_text(label, "");
    return label;
}
}  // namespace

void BaktraqScreen::Attach(Display* display) {
    if (display == nullptr || root_ != nullptr) {
        return;
    }
    DisplayLockGuard lock(display);
    display_ = display;

    root_ = lv_obj_create(lv_layer_top());
    lv_obj_remove_style_all(root_);
    lv_obj_set_size(root_, LV_PCT(100), LV_PCT(100));
    lv_obj_set_style_bg_color(root_, lv_color_black(), 0);
    lv_obj_set_style_bg_opa(root_, LV_OPA_COVER, 0);
    lv_obj_remove_flag(root_, LV_OBJ_FLAG_SCROLLABLE);

    logo_big_ = lv_image_create(root_);
    lv_image_set_src(logo_big_, &baktraq_logo_big);
    lv_obj_align(logo_big_, LV_ALIGN_CENTER, 0, -8);

    logo_small_ = lv_image_create(root_);
    lv_image_set_src(logo_small_, &baktraq_logo_small);
    lv_obj_align(logo_small_, LV_ALIGN_TOP_MID, 0, 10);

    timer_ = Label(root_, &lv_font_montserrat_28, kWhite);
    lv_obj_align(timer_, LV_ALIGN_CENTER, 0, 12);

    line_ = Label(root_, &lv_font_montserrat_14, kQuiet);
    lv_obj_set_width(line_, LV_PCT(100));
    lv_label_set_long_mode(line_, LV_LABEL_LONG_DOT);
    lv_obj_align(line_, LV_ALIGN_BOTTOM_MID, 0, -8);

    corner_ = Label(root_, &lv_font_montserrat_14, kQuiet);
    lv_obj_align(corner_, LV_ALIGN_TOP_RIGHT, -6, 4);

    // Wi-Fi set-up: three short rows under the small icon; the bottom line carries the address.
    setup_title_ = Label(root_, &lv_font_montserrat_14, kWhite);
    setup_hint_ = Label(root_, &lv_font_montserrat_14, kQuiet);
    setup_name_ = Label(root_, &lv_font_montserrat_14, kAmber);
    int row = 54;
    for (auto* label : {setup_title_, setup_hint_, setup_name_}) {
        lv_obj_set_width(label, LV_PCT(100));
        lv_label_set_long_mode(label, LV_LABEL_LONG_DOT);
        lv_obj_align(label, LV_ALIGN_TOP_MID, 0, row);
        row += 17;
    }
    lv_label_set_text(setup_title_, "Wi-Fi set-up");
    lv_label_set_text(setup_hint_, "Join on phone:");

    // The frame is four thin bars, so a breath redraws only the edges, not the whole screen.
    for (int i = 0; i < 4; i++) {
        frame_[i] = lv_obj_create(root_);
        lv_obj_remove_style_all(frame_[i]);
        lv_obj_set_style_bg_color(frame_[i], lv_color_hex(kRed), 0);
        lv_obj_set_style_bg_opa(frame_[i], LV_OPA_COVER, 0);
        if (i < 2) {
            lv_obj_set_size(frame_[i], LV_PCT(100), kFrame);
            lv_obj_align(frame_[i], i == 0 ? LV_ALIGN_TOP_MID : LV_ALIGN_BOTTOM_MID, 0, 0);
        } else {
            lv_obj_set_size(frame_[i], kFrame, LV_PCT(100));
            lv_obj_align(frame_[i], i == 2 ? LV_ALIGN_LEFT_MID : LV_ALIGN_RIGHT_MID, 0, 0);
        }
    }

    toast_ = Label(root_, &lv_font_montserrat_14, kWhite);
    lv_obj_set_width(toast_, lv_display_get_horizontal_resolution(nullptr) - 2 * kFrame);   // inside the frame
    lv_label_set_long_mode(toast_, LV_LABEL_LONG_WRAP);
    lv_obj_set_style_bg_color(toast_, lv_color_black(), 0);
    lv_obj_set_style_bg_opa(toast_, LV_OPA_COVER, 0);
    lv_obj_set_style_pad_hor(toast_, 2, 0);
    lv_obj_set_style_pad_ver(toast_, 4, 0);
    lv_obj_align(toast_, LV_ALIGN_BOTTOM_MID, 0, -kFrame);
    Show(toast_, false);

    tick_ = lv_timer_create([](lv_timer_t* timer) {
        static_cast<BaktraqScreen*>(lv_timer_get_user_data(timer))->Tick();
    }, kTickMs, this);

    look_ = Look::kHidden;
    Apply(Look::kLogo);   // the first thing anyone sees after switching on
}

void BaktraqScreen::Apply(Look look) {
    if (look == look_) {
        return;
    }
    look_ = look;
    Show(root_, look != Look::kHidden);
    Show(logo_big_, look == Look::kLogo);
    Show(corner_, look == Look::kLogo);
    Show(logo_small_, look == Look::kRecording || look == Look::kSetup);
    Show(setup_title_, look == Look::kSetup);
    Show(setup_hint_, look == Look::kSetup);
    Show(setup_name_, look == Look::kSetup);
    lv_obj_align(line_, LV_ALIGN_BOTTOM_MID, 0, look == Look::kSetup ? -4 : -8);
    Show(timer_, look == Look::kRecording);
    for (auto* bar : frame_) {
        Show(bar, look == Look::kRecording);
    }
    phase_ms_ = 0;
    shown_time_.clear();
}

void BaktraqScreen::Tick() {
    // Runs on the display's own task, which already holds the display lock.
    if (toast_left_ms_ > 0) {
        toast_left_ms_ -= kTickMs;
        if (toast_left_ms_ <= 0) {
            Show(toast_, false);
        }
    }
    if (look_ != Look::kRecording || dark_) {
        return;
    }
    int breath = loop_ ? kBreathMs * 2 : kBreathMs;                    // a loop breathes slowly
    phase_ms_ = (phase_ms_ + kTickMs) % breath;
    int half = breath / 2;
    int away = phase_ms_ < half ? phase_ms_ : breath - phase_ms_;      // 0 .. half .. 0
    int opa = 255 - (away * 175) / half;                               // 255 down to 80 and back
    for (auto* bar : frame_) {
        lv_obj_set_style_bg_opa(bar, static_cast<lv_opa_t>(opa), 0);
    }
}

void BaktraqScreen::ShowLogo(const char* line, const char* corner) {
    if (root_ == nullptr) {
        return;
    }
    DisplayLockGuard lock(display_);
    Apply(Look::kLogo);
    lv_obj_set_style_text_color(line_, lv_color_hex(kQuiet), 0);
    if (strcmp(lv_label_get_text(line_), line ? line : "") != 0) {
        lv_label_set_text(line_, line ? line : "");
    }
    if (strcmp(lv_label_get_text(corner_), corner ? corner : "") != 0) {
        lv_label_set_text(corner_, corner ? corner : "");
    }
}

void BaktraqScreen::ShowSetup(const char* hotspot, const char* address) {
    if (root_ == nullptr) {
        return;
    }
    DisplayLockGuard lock(display_);
    Apply(Look::kSetup);
    if (hotspot != nullptr) {
        if (strcmp(lv_label_get_text(setup_name_), hotspot) != 0) {
            lv_label_set_text(setup_name_, hotspot);
        }
        Show(toast_, false);   // the base firmware's long hint says the same thing, over our rows
        toast_left_ms_ = 0;
    }
    if (address != nullptr) {
        setup_address_ = address;
    }
    lv_obj_set_style_text_color(line_, lv_color_hex(kQuiet), 0);
    if (setup_address_ != lv_label_get_text(line_)) {
        lv_label_set_text(line_, setup_address_.c_str());
    }
}

void BaktraqScreen::ShowRecording(int seconds, Where where) { ShowRunning(seconds, where, false); }

void BaktraqScreen::ShowLoop(int seconds, Where where) { ShowRunning(seconds, where, true); }

void BaktraqScreen::SetDark(bool dark) { dark_ = dark; }

void BaktraqScreen::ShowRunning(int seconds, Where where, bool loop) {
    if (root_ == nullptr) {
        return;
    }
    char text[16];
    if (seconds >= 3600) {
        snprintf(text, sizeof(text), "%d:%02d:%02d", seconds / 3600, seconds % 3600 / 60, seconds % 60);
    } else {
        snprintf(text, sizeof(text), "%d:%02d", seconds / 60, seconds % 60);
    }
    const char* line = loop ? (where == Where::kSending ? "LOOP" : where == Where::kOnGadget ? "LOOP  on gadget" : "LOOP  connecting")
                            : (where == Where::kSending ? "REC" : where == Where::kOnGadget ? "REC  on gadget" : "REC  connecting");
    uint32_t color = where == Where::kConnecting ? kQuiet : loop || where == Where::kOnGadget ? kAmber : kRed;
    DisplayLockGuard lock(display_);
    Apply(Look::kRecording);
    if (loop != loop_) {
        loop_ = loop;
        for (auto* bar : frame_) {
            lv_obj_set_style_bg_color(bar, lv_color_hex(loop ? kAmber : kRed), 0);
        }
    }
    if (shown_time_ != text) {
        shown_time_ = text;
        lv_label_set_text(timer_, text);
    }
    if (strcmp(lv_label_get_text(line_), line) != 0) {
        lv_label_set_text(line_, line);
    }
    lv_obj_set_style_text_color(line_, lv_color_hex(color), 0);
}

void BaktraqScreen::Hide() {
    if (root_ == nullptr) {
        return;
    }
    DisplayLockGuard lock(display_);
    Apply(Look::kHidden);
}

void BaktraqScreen::Toast(const char* text, int duration_ms) {
    if (root_ == nullptr || text == nullptr) {
        return;
    }
    DisplayLockGuard lock(display_);
    lv_label_set_text(toast_, text);
    Show(toast_, text[0] != 0);
    lv_obj_move_foreground(toast_);
    toast_left_ms_ = text[0] != 0 ? (duration_ms > 0 ? duration_ms : 3000) : 0;
}

bool BaktraqScreen::Snapshot(std::vector<uint8_t>& pixels, int& width, int& height) {
    if (root_ == nullptr) {
        return false;
    }
    DisplayLockGuard lock(display_);
    if (look_ == Look::kHidden) {
        return false;
    }
    lv_draw_buf_t* shot = lv_snapshot_take(root_, LV_COLOR_FORMAT_RGB565);
    if (shot == nullptr) {
        return false;
    }
    width = shot->header.w;
    height = shot->header.h;
    pixels.resize(static_cast<size_t>(width) * height * 2);
    for (int y = 0; y < height; y++) {
        memcpy(pixels.data() + static_cast<size_t>(y) * width * 2, shot->data + static_cast<size_t>(y) * shot->header.stride,
               static_cast<size_t>(width) * 2);
    }
    lv_draw_buf_destroy(shot);
    return true;
}
