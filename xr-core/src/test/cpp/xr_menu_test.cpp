#include "XrMenu.h"
#include "xr_skeleton.h"
#include <cassert>
#include <cstring>
#include <limits>
#include <vector>

using namespace droiddeck;
using namespace droiddeck::xr;

static void near(float value, float expected) { assert(std::abs(value - expected) < .00001f); }

static DroidDeckXrPoseV2 pose(Vec3 position, Quat rotation = {}) {
    return {{float(position.x), float(position.y), float(position.z)},
        {float(rotation.x), float(rotation.y), float(rotation.z), float(rotation.w)}, 15};
}

static DroidDeckXrPose head(Vec3 position, Quat rotation = {}) {
    return {{float(rotation.x), float(rotation.y), float(rotation.z), float(rotation.w)},
        {float(position.x), float(position.y), float(position.z)}, 15};
}

static void testGeometry() {
    const auto panel = menuPlacement(head({0, 1.6, 0}));
    assert(poseValid(panel));
    near(panel.position[0], 0); near(panel.position[1], 1.6f); near(panel.position[2], -1.4f);
    for (float x : {-.4f, 0.f, .4f}) for (float y : {-.3f, 0.f, .3f}) {
        const auto hit = menuHit(panel, pose({x, 1.6+y, 0}));
        assert(hit.valid); near(hit.x, .5f+x/kMenuWidthMeters); near(hit.y, .5f-y/kMenuHeightMeters);
    }
    assert(!menuHit(panel, pose({.5, 1.6, 0})).valid);
    assert(!menuHit(panel, pose({0, 2.1, 0})).valid);
    assert(!menuHit(panel, pose({0, 1.6, -2}, AboutY(M_PI))).valid);
    assert(!menuHit(panel, pose({0, 1.6, 0}, AboutY(M_PI/2))).valid);
    assert(!menuHit(panel, pose({0, 1.6, 0}, AboutY(M_PI))).valid);
    for (double yaw : {-1.2, .4, 2.5}) {
        const Vec3 origin{2, 1.7, 3};
        const auto rotation = AboutY(yaw);
        const auto placed = menuPlacement(head(origin, rotation * AboutX(.7)));
        const auto ray = pose(origin + Rotate(rotation, {.2, -.1, 0}), rotation);
        const auto hit = menuHit(placed, ray);
        assert(hit.valid); near(hit.x, .5f+.2f/kMenuWidthMeters); near(hit.y, .5f+.1f/kMenuHeightMeters);
    }
    auto invalid = head({0, 1.6, 0}); invalid.flags = 1;
    assert(!poseValid(menuPlacement(invalid)));
    invalid.flags = 15; invalid.position[0] = std::numeric_limits<float>::quiet_NaN();
    assert(!poseValid(menuPlacement(invalid)));
    auto invalidRay = pose({0, 1.6, 0}); invalidRay.orientation[3] = 0;
    assert(!menuHit(panel, invalidRay).valid);
}

static void testPointer() {
    MenuPointer pointer;
    std::vector<int> events;
    const auto emit = [&](int action, float x, float y) {
        assert(x >= 0 && x <= 1 && y >= 0 && y <= 1); events.push_back(action);
    };
    std::array<MenuHit, 2> hits{{{true, .2f, .4f}, {true, .7f, .6f}}};
    pointer.update(hits, {true, true}, emit);
    assert(events == std::vector<int>{7});
    pointer.update(hits, {false, false}, emit);
    pointer.update(hits, {true, false}, emit);
    assert(events.back() == 0);
    pointer.update(hits, {true, true}, emit);
    assert(events.back() == 2);
    hits[0].valid = false;
    pointer.update(hits, {true, true}, emit);
    assert(events.back() == 3);
    hits[0].valid = true;
    pointer.update(hits, {true, true}, emit);
    assert(events.back() == 7);
    pointer.update(hits, {false, false}, emit);
    pointer.update(hits, {false, true}, emit);
    assert(events.back() == 0);
    const auto before = events.size();
    pointer.update(hits, {false, false}, emit);
    assert(events.size() == before+2 && events[before] == 1 && events.back() == 7);
    pointer.cancel(emit);
    assert(events.back() == 3);
    const auto after = events.size();
    pointer.cancel(emit);
    assert(events.size() == after);
    pointer.update(hits, {false, false}, emit, {false, true});
    pointer.update(hits, {true, false}, emit);
    assert(events.back() == 7);
    pointer.update(hits, {false, false}, emit);
    pointer.update(hits, {true, false}, emit);
    assert(events.back() == 0);
    pointer.update(hits, {false, false}, emit, {false, true});
    assert(events.back() == 3);
    pointer.update(hits, {true, false}, emit);
    assert(events.back() == 7);
}

static void testDelayedDetach() {
    MenuLifecycle menu;
    int hidden = 0, destroyed = 0;
    bool paused = false;
    const auto close = [&] {
        menu.close([&] { ++hidden; }, [&] { return paused; }, [&] { ++destroyed; });
    };
    menu.request(0);
    assert(menu.capturing() && !menu.visible());
    menu.frameReady(true, 0);
    assert(menu.visible());
    close();
    assert(menu.closing() && !menu.visible() && !menu.capturing());
    menu.request(0);
    menu.frameReady(true, 0);
    close();
    assert(menu.closing() && !menu.visible() && hidden == 1 && destroyed == 0);
    paused = true;
    close();
    close();
    assert(!menu.closing() && hidden == 1 && destroyed == 1);
    menu.request(0);
    assert(menu.capturing() && !menu.visible());
}

static void testMenuTimeout() {
    MenuLifecycle menu;
    constexpr int64_t second = 1'000'000'000;
    menu.request(0);
    menu.request(4 * second);
    menu.frameReady(false, 4 * second);
    assert(!menu.timedOut(4 * second) && menu.timedOut(5 * second));
    menu.close([] {}, [] { return true; }, [] {});
    assert(!menu.capturing());
    menu.request(6 * second);
    assert(!menu.timedOut(6 * second));
    menu.frameReady(true, 7 * second);
    assert(!menu.timedOut(30 * second));
    menu.frameReady(false, 30 * second);
    assert(!menu.timedOut(31 * second) && menu.timedOut(35 * second));
}

static void testGripLoss() {
    MenuInputSuppression filter;
    auto input = droiddeck_xr_input_v2_neutral(1, 1);
    input.flags = DROIDDECK_XR_INPUT_FOCUSED;
    const auto sample = [&](bool open, bool active, float trigger) {
        DroidDeckXrTracking packet{};
        packet.hands[0].active = active;
        packet.hands[0].trigger = trigger;
        std::array<MenuActionValidity, 2> actions{};
        actions[0].trigger = active;
        filter.filter(input, packet, open, true, {}, actions);
        return packet.hands[0].trigger;
    };
    assert(sample(true, false, 1) == 0);
    assert(sample(false, false, 1) == 0);
    assert(sample(false, false, 0) == 0);
    assert(sample(false, true, 1) == 0);
    assert(sample(false, true, 0) == 0);
    assert(sample(false, true, 1) == 1);
}

static void testInactiveActions() {
    MenuInputSuppression filter;
    auto input = droiddeck_xr_input_v2_neutral(1, 1);
    input.flags = DROIDDECK_XR_INPUT_FOCUSED;
    constexpr auto primary = DROIDDECK_XR_PRIMARY_CLICK;
    constexpr auto secondary = DROIDDECK_XR_SECONDARY_CLICK;
    const MenuActionValidity all{true, true, true, primary | secondary};
    const auto sample = [&](bool open, MenuActionValidity valid, bool down) {
        DroidDeckXrTracking packet{};
        auto &hand = packet.hands[0];
        hand.active = 1;
        if (down) {
            hand.trigger = hand.squeeze = hand.stick[1] = 1;
            hand.buttons = primary | secondary;
        }
        std::array<MenuActionValidity, 2> actions{};
        actions[0] = valid;
        filter.filter(input, packet, open, true, {}, actions);
        return hand;
    };
    sample(false, {true, false, true, primary}, false);
    sample(true, {}, false);
    sample(false, {}, false);
    const auto recovered = sample(false, all, true);
    assert(!recovered.trigger && !recovered.stick[1] && recovered.squeeze == 1 && recovered.buttons == secondary);
    sample(false, all, false);
    sample(true, all, true);
    sample(false, {false, true, false, secondary}, false);
    auto held = sample(false, all, true);
    assert(!held.trigger && held.squeeze == 1 && !held.stick[1] && held.buttons == secondary);
    sample(false, all, false);
    auto pressed = sample(false, all, true);
    assert(pressed.trigger == 1 && pressed.stick[1] == 1 && pressed.buttons == (primary | secondary));
    sample(true, all, true);
    sample(false, {true, false, true, primary}, false);
    held = sample(false, all, true);
    assert(held.trigger == 1 && !held.squeeze && held.stick[1] == 1 && held.buttons == primary);
}

static void testOpticalHandoff() {
    MenuInputSuppression filter;
    const auto sample = [&](bool open, bool ready, float pinch) {
        auto input = droiddeck_xr_input_v2_neutral(1, 1);
        input.flags = DROIDDECK_XR_INPUT_FOCUSED | DROIDDECK_XR_INPUT_HAND_MODE;
        auto &hand = input.hands[0];
        if (ready) {
            hand.status_bits = DROIDDECK_XR_PINCH_ACTIVE;
            hand.ready_bits = DROIDDECK_XR_PINCH;
            hand.pinch = pinch;
        }
        DroidDeckXrTracking packet{};
        filter.filter(input, packet, open);
        return hand.pinch;
    };
    sample(false, true, 0);
    sample(true, false, 0);
    sample(false, false, 0);
    assert(sample(false, true, 1) == 0);
    sample(false, true, 0);
    assert(sample(false, true, 1) == 1);
    sample(true, true, 1);
    sample(false, false, 0);
    DroidDeckXrTracking packet{};
    packet.hands[0].active = DROIDDECK_XR_JOYCON_ACTIVE;
    auto input = droiddeck_xr_input_v2_neutral(1, 1);
    input.flags = DROIDDECK_XR_INPUT_FOCUSED;
    filter.filter(input, packet, false);
    assert(sample(false, true, 1) == 1);
}

static void testInputSuppression() {
    auto raw = droiddeck_xr_input_v2_neutral(1, 1);
    raw.sample_monotonic_ns = 1000000000;
    raw.flags = DROIDDECK_XR_INPUT_FOCUSED | DROIDDECK_XR_INPUT_HAND_MODE | DROIDDECK_XR_INPUT_GAMEPAD_MENU;
    raw.gamepad_menu_sequence = 7;
    for (auto &hand : raw.hands) {
        hand.aim = hand.grip = pose({.2, 1.2, -.3});
        hand.source = DROIDDECK_XR_SOURCE_RUNTIME_ACTION;
        hand.capability_bits = hand.ready_bits = DROIDDECK_XR_SELECT | DROIDDECK_XR_PINCH | DROIDDECK_XR_GRASP;
        hand.status_bits = DROIDDECK_XR_GRIP_ACTIVE | DROIDDECK_XR_AIM_ACTIVE | DROIDDECK_XR_SELECT_ACTIVE |
            DROIDDECK_XR_PINCH_ACTIVE | DROIDDECK_XR_GRASP_ACTIVE;
    }
    raw.hands[0].pinch = raw.hands[0].grasp = 1;
    raw.hands[1].grasp = 1;
    DroidDeckXrTracking tracking{};
    tracking.hands[1].active = DROIDDECK_XR_JOYCON_ACTIVE;
    tracking.hands[1].pose = head({.2, 1.2, -.3});
    tracking.hands[1].buttons = DROIDDECK_XR_JOYCON_6DOF | DROIDDECK_XR_PRIMARY_CLICK;
    tracking.hands[1].trigger = 1; tracking.hands[1].stick[0] = .8f;
    MenuInputSuppression suppression;
    auto input = raw; auto packet = tracking;
    suppression.filter(input, packet, true);
    assert(input.hands[0].pinch == 0 && input.hands[0].grasp == 0 && !input.hands[0].ready_bits);
    assert(!(input.flags & DROIDDECK_XR_INPUT_GAMEPAD_MENU) && input.gamepad_menu_sequence == 0);
    assert(packet.hands[1].trigger == 0 && packet.hands[1].stick[0] == 0);
    assert(packet.hands[1].buttons == DROIDDECK_XR_JOYCON_6DOF);
    assert(packet.hands[1].active == DROIDDECK_XR_JOYCON_ACTIVE);
    assert(std::memcmp(&packet.hands[1].pose, &tracking.hands[1].pose, sizeof(DroidDeckXrPose)) == 0);
    assert(std::memcmp(&input.hands[0].aim, &raw.hands[0].aim, sizeof(DroidDeckXrPoseV2)) == 0);
    raw.hands[0].select = 1;
    tracking.hands[1].squeeze = 1;
    tracking.hands[1].buttons |= DROIDDECK_XR_SECONDARY_CLICK;
    tracking.hands[1].stick[0] = .7f;
    for (int frame = 0; frame < 2; ++frame) {
        input = raw; packet = tracking;
        suppression.filter(input, packet, false);
        assert(input.hands[0].pinch == 0 && input.hands[0].grasp == 0 && input.hands[0].select == 0);
        assert(!(input.hands[0].ready_bits & DROIDDECK_XR_SELECT));
        assert(packet.hands[1].trigger == 0 && packet.hands[1].stick[0] == 0 && packet.hands[1].squeeze == 0);
        assert(packet.hands[1].buttons == DROIDDECK_XR_JOYCON_6DOF);
    }
    raw.hands[0].pinch = raw.hands[0].select = 0;
    tracking.hands[1].trigger = tracking.hands[1].squeeze = tracking.hands[1].stick[0] = 0;
    tracking.hands[1].buttons = DROIDDECK_XR_JOYCON_6DOF;
    input = raw; packet = tracking; suppression.filter(input, packet, false);
    raw.hands[0].pinch = raw.hands[0].select = 1;
    tracking.hands[1].stick[0] = .6f;
    tracking.hands[1].trigger = tracking.hands[1].squeeze = 1;
    tracking.hands[1].buttons |= DROIDDECK_XR_PRIMARY_CLICK | DROIDDECK_XR_SECONDARY_CLICK;
    input = raw; packet = tracking; suppression.filter(input, packet, false);
    assert(input.hands[0].pinch == 1 && input.hands[0].select == 1 && input.hands[0].grasp == 0);
    assert(packet.hands[1].squeeze == 1 && (packet.hands[1].buttons & DROIDDECK_XR_SECONDARY_CLICK));
    assert(packet.hands[1].trigger == 1 && (packet.hands[1].buttons & DROIDDECK_XR_PRIMARY_CLICK));
    assert(input.hands[1].grasp == 1 && packet.hands[1].stick[0] == .6f);
    ++raw.origin_epoch;
    input = raw; packet = tracking; suppression.filter(input, packet, false);
    assert(input.hands[0].grasp == 1);
}

static void testStickHandoff() {
    MenuInputSuppression filter;
    auto input = droiddeck_xr_input_v2_neutral(1, 1);
    input.flags = DROIDDECK_XR_INPUT_FOCUSED;
    const auto sample = [&](bool open, float x, float y, bool ready = true, bool released = false) {
        DroidDeckXrTracking packet{};
        auto &hand = packet.hands[0];
        hand.active = ready ? DROIDDECK_XR_JOYCON_ACTIVE : 0;
        hand.stick[0] = x; hand.stick[1] = y;
        hand.buttons = DROIDDECK_XR_STICK_TOUCH;
        filter.filter(input, packet, open, ready, {released, false});
        return hand;
    };
    sample(true, 0, 0);
    assert(sample(false, .8f, 0).stick[0] == 0);
    const auto rotated = sample(false, 0, .8f);
    assert(rotated.stick[1] == 0 && !(rotated.buttons & DROIDDECK_XR_STICK_TOUCH));
    sample(false, 0, 0, false);
    assert(sample(false, .08f, .08f).stick[0] == 0);
    input.flags = 0;
    sample(false, 0, 0);
    input.flags = DROIDDECK_XR_INPUT_FOCUSED;
    assert(sample(false, .8f, 0).stick[0] == 0);
    sample(false, 0, 0);
    assert(sample(false, 0, .8f).stick[1] == .8f);
    sample(true, .8f, 0);
    sample(false, 0, 0, false);
    assert(sample(false, .8f, 0, true, true).stick[0] == .8f);
    sample(true, .8f, 0);
    sample(false, 0, 0);
    assert(sample(false, .8f, 0).stick[0] == .8f);
}

static void testJoyConRayUsesExistingPose() {
    auto input = droiddeck_xr_input_v2_neutral(1, 1);
    input.sample_monotonic_ns = 1000000000;
    input.flags = DROIDDECK_XR_INPUT_FOCUSED | DROIDDECK_XR_INPUT_HAND_MODE;
    const auto headPose = head({0, 1.6, 0});
    const auto panel = menuPlacement(headPose);
    for (int side = 0; side < 2; ++side) for (bool optical : {false, true}) {
        JoyConHandPose estimate;
        JoyConHandControls controls;
        controls.active = true; controls.head = headPose; controls.pose = head({}, {});
        controls.pose.flags = 5; controls.opticalPosition = optical;
        controls.sampledNs = input.sample_monotonic_ns;
        input.hands[side].grip = pose({side ? .15 : -.15, 1.4, -.2}, AboutY(1.2));
        input.hands[side].source = DROIDDECK_XR_SOURCE_RUNTIME_ACTION;
        input.hands[side].status_bits = DROIDDECK_XR_GRIP_ACTIVE;
        const auto ray = estimate.update(controls, input, {}, side, input.sample_monotonic_ns);
        assert(poseValid(ray));
        near(ray.orientation[0], 0); near(ray.orientation[1], 0); near(ray.orientation[2], 0); near(ray.orientation[3], 1);
        const auto hit = menuHit(panel, ray);
        if (optical) {
            assert(hit.valid);
            near(hit.x, .5f + (side ? .15f : -.15f)/kMenuWidthMeters);
            near(hit.y, .5f + .2f/kMenuHeightMeters);
        }
    }
}

int main() {
    testGeometry(); testPointer(); testDelayedDetach(); testMenuTimeout(); testGripLoss(); testInactiveActions();
    testInputSuppression(); testOpticalHandoff(); testStickHandoff(); testJoyConRayUsesExistingPose();
}
