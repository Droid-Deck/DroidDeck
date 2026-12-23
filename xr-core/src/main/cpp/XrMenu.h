#pragma once
#include "arm_model.h"
#include "xr_hand_input.h"
#include <array>

namespace droiddeck::xr {

inline constexpr int kMenuWidth = 1280, kMenuHeight = 960;
inline constexpr float kMenuWidthMeters = .9f, kMenuHeightMeters = .675f, kMenuDistanceMeters = 1.4f;

inline DroidDeckXrPoseV2 menuPlacement(const DroidDeckXrPose &head) {
    DroidDeckXrPoseV2 input{{head.position[0], head.position[1], head.position[2]},
        {head.orientation[0], head.orientation[1], head.orientation[2], head.orientation[3]}, head.flags};
    if (!poseValid(input)) return {};
    const auto rotation = AboutY(HeadHeading({head.orientation[3], head.orientation[0], head.orientation[1], head.orientation[2]}));
    const auto position = Vec3{head.position[0], head.position[1], head.position[2]} + Rotate(rotation, {0, 0, -kMenuDistanceMeters});
    return {{float(position.x), float(position.y), float(position.z)},
        {float(rotation.x), float(rotation.y), float(rotation.z), float(rotation.w)}, 3};
}

class MenuLifecycle {
public:
    bool capturing() const { return state_ == Waiting || state_ == Visible; }
    bool visible() const { return state_ == Visible; }
    bool closing() const { return state_ == Detaching; }

    void request(int64_t now) {
        if (state_ == Closed) { state_ = Waiting; waitingSince_ = now; }
    }
    bool timedOut(int64_t now) const {
        return state_ == Waiting && now - waitingSince_ >= 5'000'000'000LL;
    }
    void frameReady(bool ready, int64_t now) {
        if (!capturing()) return;
        if (!ready && visible()) waitingSince_ = now;
        state_ = ready ? Visible : Waiting;
    }

    template<class Hide, class Detached, class Destroy>
    void close(Hide hide, Detached detached, Destroy destroy) {
        if (state_ == Closed) return;
        if (state_ != Detaching) {
            state_ = Detaching;
            hide();
        }
        if (!detached()) return;
        destroy();
        state_ = Closed;
    }

private:
    int64_t waitingSince_ = 0;
    enum { Closed, Waiting, Visible, Detaching } state_ = Closed;
};

struct MenuHit { bool valid = false; float x = 0, y = 0; };

inline MenuHit menuHit(const DroidDeckXrPoseV2 &panel, const DroidDeckXrPoseV2 &ray) {
    if (!poseValid(panel) || !poseValid(ray)) return {};
    const Quat inverse = Conjugate({panel.orientation[3], panel.orientation[0], panel.orientation[1], panel.orientation[2]});
    const Quat rotation{ray.orientation[3], ray.orientation[0], ray.orientation[1], ray.orientation[2]};
    const auto origin = Rotate(inverse, Vec3{ray.position[0]-panel.position[0], ray.position[1]-panel.position[1], ray.position[2]-panel.position[2]});
    const auto direction = Rotate(inverse, Rotate(rotation, {0, 0, -1}));
    if (origin.z <= 0 || direction.z >= -1e-6) return {};
    const auto point = origin + direction * (-origin.z / direction.z);
    const double x = .5 + point.x / kMenuWidthMeters, y = .5 - point.y / kMenuHeightMeters;
    if (x < 0 || x > 1 || y < 0 || y > 1) return {};
    return {true, float(x), float(y)};
}

class MenuPointer {
public:
    template<class Emit> void cancel(Emit emit) {
        if (hover_ || down_ >= 0) emit(3, last_.x, last_.y);
        hover_ = false; down_ = -1; armed_ = {};
    }

    template<class Emit> void update(const std::array<MenuHit, 2> &hits, const std::array<bool, 2> &pressed, Emit emit,
                                     std::array<bool, 2> valid = {true, true}) {
        for (int hand = 0; hand < 2; ++hand) {
            if (!valid[hand]) armed_[hand] = false;
            else if (!pressed[hand]) armed_[hand] = true;
        }
        if (down_ >= 0) {
            if (!valid[down_] || !hits[down_].valid) { cancel(emit); return; }
            last_ = hits[down_];
            if (pressed[down_]) { emit(2, last_.x, last_.y); return; }
            emit(1, last_.x, last_.y); down_ = -1;
        }
        int selected = -1;
        for (int hand : {1, 0}) if (hits[hand].valid && pressed[hand] && armed_[hand]) { selected = hand; break; }
        if (selected < 0) for (int hand : {1, 0}) if (hits[hand].valid) { selected = hand; break; }
        if (selected < 0) { cancel(emit); return; }
        hover_ = true; last_ = hits[selected];
        if (pressed[selected] && armed_[selected]) {
            down_ = selected; armed_[selected] = false; emit(0, last_.x, last_.y);
        } else emit(7, last_.x, last_.y);
    }

private:
    int down_ = -1;
    bool hover_ = false;
    std::array<bool, 2> armed_{};
    MenuHit last_{};
};

inline void menuSuppressInput(DroidDeckXrInputV2 &input) {
    input.flags &= ~DROIDDECK_XR_INPUT_GAMEPAD_MENU;
    input.gamepad_menu_sequence = 0;
    for (auto &hand : input.hands) {
        hand.select = hand.pinch = hand.grasp = 0;
        hand.ready_bits = 0;
    }
}

inline void menuSuppressInput(DroidDeckXrHand &hand) {
    hand.trigger = hand.squeeze = hand.stick[0] = hand.stick[1] = 0;
    hand.buttons &= DROIDDECK_XR_JOYCON_6DOF;
}

struct MenuActionValidity {
    bool trigger = false, squeeze = false, stick = false;
    uint32_t buttons = 0;
};

class MenuInputSuppression {
public:
    void filter(DroidDeckXrInputV2 &input, DroidDeckXrTracking &tracking, bool open, bool controlsReady = true,
                std::array<bool, 2> stickReleased = {}, std::array<MenuActionValidity, 2> actions = {}) {
        if (generation_ != input.session_generation || epoch_ != input.origin_epoch) {
            held_ = buttons_ = seen_ = seenButtons_ = {};
            sources_ = {};
            wasOpen_ = false;
            generation_ = input.session_generation; epoch_ = input.origin_epoch;
        }
        // Unfocused packets contain synthetic zeros, not physical releases.
        if (!controlsReady || !(input.flags & DROIDDECK_XR_INPUT_FOCUSED)) {
            wasOpen_ |= open;
            menuSuppressInput(input);
            for (auto &hand : tracking.hands) menuSuppressInput(hand);
            return;
        }
        const bool capture = open || wasOpen_;
        wasOpen_ = open;
        for (int side = 0; side < 2; ++side) {
            auto &hand = tracking.hands[side];
            auto &optical = input.hands[side];
            const bool joyCon = hand.active == DROIDDECK_XR_JOYCON_ACTIVE;
            const auto valid = joyCon ? MenuActionValidity{true, true, true, ~0u} : actions[side];
            const auto source = joyCon ? JoyCon : (input.flags & DROIDDECK_XR_INPUT_HAND_MODE)
                ? (optical.status_bits ? Optical : None)
                : (hand.active || hand.trigger || hand.squeeze || valid.trigger || valid.squeeze || valid.stick || valid.buttons ? Controller : None);
            if (source != None && source != sources_[side]) {
                sources_[side] = source;
                held_[side] = buttons_[side] = seen_[side] = seenButtons_[side] = 0;
            }
            // Previously bound actions need a real release even if inactive throughout the menu.
            if (capture) {
                held_[side] |= seen_[side];
                buttons_[side] |= seenButtons_[side];
            }
            const auto suppress = [&](float &value, uint32_t bit, bool canRelease) {
                if (canRelease) seen_[side] |= bit;
                if (std::isfinite(value) && std::abs(value) <= .25f) {
                    if (canRelease) held_[side] &= ~bit;
                } else if (capture) held_[side] |= bit;
                if (open || (held_[side] & bit)) { value = 0; return true; }
                return false;
            };
            suppress(hand.trigger, 1, valid.trigger);
            suppress(hand.squeeze, 2, valid.squeeze);
            if (valid.stick) seen_[side] |= 4u;
            seenButtons_[side] |= valid.buttons & ~DROIDDECK_XR_JOYCON_6DOF;
            const float x = hand.stick[0], y = hand.stick[1];
            // Android can observe a physical center between two focused XR frames.
            if (!open && joyCon && stickReleased[side]) held_[side] &= ~4u;
            else if (valid.stick) {
                if (x*x + y*y <= .1f*.1f) held_[side] &= ~4u;
                else if (capture) held_[side] |= 4u;
            }
            buttons_[side] &= hand.buttons | ~valid.buttons;
            if (capture) buttons_[side] |= hand.buttons & ~DROIDDECK_XR_JOYCON_6DOF;
            hand.buttons &= ~buttons_[side];
            if (held_[side] & 4u) {
                hand.stick[0] = hand.stick[1] = 0;
                hand.buttons &= ~DROIDDECK_XR_STICK_TOUCH;
            }
            if (!hand.active && (input.flags & DROIDDECK_XR_INPUT_HAND_MODE)) {
                const auto ready = [&](uint32_t bit, uint32_t active) {
                    return (optical.ready_bits & bit) && (optical.status_bits & active);
                };
                if (suppress(optical.select, 8, ready(DROIDDECK_XR_SELECT, DROIDDECK_XR_SELECT_ACTIVE)))
                    optical.ready_bits &= ~DROIDDECK_XR_SELECT;
                if (suppress(optical.pinch, 16, ready(DROIDDECK_XR_PINCH, DROIDDECK_XR_PINCH_ACTIVE)))
                    optical.ready_bits &= ~DROIDDECK_XR_PINCH;
                if (suppress(optical.grasp, 32, ready(DROIDDECK_XR_GRASP, DROIDDECK_XR_GRASP_ACTIVE)))
                    optical.ready_bits &= ~DROIDDECK_XR_GRASP;
            }
        }
        if (open) {
            menuSuppressInput(input);
            for (auto &hand : tracking.hands) menuSuppressInput(hand);
        }
    }

private:
    enum Source { None, Controller, Optical, JoyCon };
    std::array<Source, 2> sources_{};
    std::array<uint32_t, 2> held_{}, buttons_{}, seen_{}, seenButtons_{};
    bool wasOpen_ = false;
    uint64_t generation_ = 0, epoch_ = 0;
};

}
