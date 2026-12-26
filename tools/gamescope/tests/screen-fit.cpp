#include "screen_fit.h"

#include <cassert>

static void expect( screen_fit_t fit, int width, int height, bool fits )
{
	assert( fit.width == width && fit.height == height && fit.fits == fits );
}

static constexpr screen_size_t k_Base = { 1280, 720 };
static constexpr screen_size_t k_Tall = { 1280, 800 };
static constexpr screen_size_t k_None = {};
static constexpr uint64_t k_ulTimeout = screen_fit_state_t::k_ulTimeout;

struct screen
{
	screen_fit_state_t state;
	screen_size_t root = k_Base;
	uint64_t now = 1;

	screen_size_t focus( unsigned long window, int w, int h, bool single_axis = true )
	{
		const screen_size_t base = state.base_size( root );
		return state.request( screen_fit( 0, 0, w, h, base.width, base.height, single_axis ), window, root, now );
	}
	screen_size_t show( unsigned long window, int w, int h, bool fullscreen, bool single_axis = true )
	{
		const screen_size_t base = state.base_size( root );
		return state.request( screen_fit( 0, 0, w, h, base.width, base.height, single_axis, fullscreen ), window, root, now );
	}

	void configure( screen_size_t size )
	{
		root = size;
		state.configured( size );
	}
};

static void test_focus_returns_to_a_small_window_after_a_finished_grow()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall && s.state.pending() );
	s.configure( k_Tall );
	assert( !s.state.pending() );
	assert( s.focus( 1, 900, 800 ) == k_None );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.pending() && !s.state.base );
	assert( s.focus( 2, 800, 600 ) == k_None );
}

static void test_focus_change_during_a_pending_grow()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	assert( s.focus( 1, 900, 800 ) == k_None );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	assert( s.focus( 2, 800, 600 ) == k_None );
	s.configure( k_Tall );
	assert( s.state.pending() );
	assert( s.focus( 2, 800, 600 ) == k_None );
	s.configure( k_Base );
	assert( !s.state.pending() && !s.state.base );
	assert( s.focus( 2, 800, 600 ) == k_None );
}

static void test_focus_change_to_a_window_that_may_not_grow_during_a_pending_grow()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	assert( s.focus( 2, 900, 800, false ) == k_Base );
	s.configure( k_Tall );
	s.configure( k_Base );
	assert( !s.state.pending() && !s.state.base );
}

static void test_focus_change_back_during_a_pending_restore()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( k_Tall );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	assert( s.state.base == k_Base );
	s.configure( k_Base );
	assert( s.state.pending() );
	assert( s.focus( 1, 900, 800 ) == k_None );
	s.configure( k_Tall );
	assert( !s.state.pending() );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.base );
}

static void test_a_missed_notify_ends_with_the_screen_as_it_is()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.now += k_ulTimeout - 1;
	assert( !s.state.expired( s.now ) );
	s.now += 1;
	assert( s.state.expired( s.now ) );
	s.root = k_Tall;
	s.state.give_up( s.root );
	assert( !s.state.pending() && !s.state.expired( s.now ) );
	assert( s.focus( 1, 900, 800 ) == k_None );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.pending() );
}

static void test_a_request_without_effect_does_not_block_later_fits()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.now += k_ulTimeout;
	assert( s.state.expired( s.now ) );
	s.state.give_up( s.root );
	assert( !s.state.pending() );
	assert( s.focus( 1, 900, 800 ) == k_None && !s.state.pending() );
	assert( s.focus( 3, 1500, 600 ) == ( screen_size_t{ 1500, 720 } ) );
	s.configure( { 1500, 720 } );
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( k_Tall );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.pending() && !s.state.base );
}

static void test_a_restore_without_effect_keeps_the_size_to_go_back_to()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( k_Tall );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.now += k_ulTimeout;
	assert( s.state.expired( s.now ) );
	s.state.give_up( s.root );
	assert( s.state.base == k_Base );
	assert( s.focus( 2, 800, 600 ) == k_None && !s.state.pending() );
	assert( s.focus( 1, 900, 800 ) == k_None );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.pending() && !s.state.base );
	assert( s.focus( 1, 900, 800 ) == k_Tall );
}

static void test_a_restore_without_effect_lets_another_window_grow_the_screen()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( k_Tall );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.now += k_ulTimeout;
	s.state.give_up( s.root );
	assert( s.focus( 3, 900, 760 ) == ( screen_size_t{ 1280, 760 } ) );
	s.configure( { 1280, 760 } );
	assert( s.focus( 2, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.base );
}

static void test_a_second_grow_without_effect_keeps_the_size_to_go_back_to()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( k_Tall );
	assert( s.focus( 2, 1500, 700 ) == ( screen_size_t{ 1500, 720 } ) );
	s.now += k_ulTimeout;
	s.state.give_up( s.root );
	assert( s.state.base == k_Base );
	assert( s.focus( 3, 800, 600 ) == k_Base );
	s.configure( k_Base );
	assert( !s.state.base );
}

static void test_another_screen_size_replaces_the_size_to_go_back_to()
{
	const screen_size_t large = { 1920, 1080 };
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( k_Tall );
	s.configure( large );
	assert( !s.state.base );
	assert( s.focus( 1, 900, 800 ) == k_None );
	assert( s.focus( 2, 800, 600 ) == k_None );
	assert( s.focus( 1, 900, 1200 ) == ( screen_size_t{ 1920, 1200 } ) );
	s.configure( { 1920, 1200 } );
	assert( s.focus( 2, 800, 600 ) == large );
}

static void test_a_size_set_elsewhere_during_a_pending_grow_is_kept()
{
	const screen_size_t large = { 1920, 1080 };
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.state = {};
	s.configure( k_Tall );
	assert( s.focus( 2, 800, 600 ) == k_None );
	s.configure( large );
	assert( !s.state.pending() && !s.state.base );
	assert( s.focus( 2, 800, 600 ) == k_None );
	assert( s.focus( 1, 900, 1200 ) == ( screen_size_t{ 1920, 1200 } ) );
	s.configure( { 1920, 1200 } );
	assert( s.focus( 2, 800, 600 ) == large );
}

static void test_another_change_of_the_screen_does_not_end_the_wait_early()
{
	screen s;
	assert( s.focus( 1, 900, 800 ) == k_Tall );
	s.configure( { 1920, 1080 } );
	assert( s.state.pending() );
	s.now += k_ulTimeout;
	assert( s.state.expired( s.now ) );
	s.state.give_up( s.root );
	assert( !s.state.pending() );
}

static constexpr screen_size_t k_Wide = { 1590, 720 };
static constexpr screen_size_t k_WideTall = { 1590, 749 };

// A window with a menu bar, taller than the screen, that the program then makes full screen.
static void test_a_tall_window_that_turns_full_screen_gets_the_base_size_back()
{
	screen s;
	s.root = k_Wide;
	assert( s.show( 1, 1280, 749, false ) == k_WideTall );
	s.configure( k_WideTall );
	assert( s.show( 1, 1590, 749, false ) == k_None );
	assert( s.show( 1, 1590, 749, true ) == k_Wide );
	assert( s.show( 1, 1590, 749, true ) == k_None && s.state.pending() );
	s.configure( k_Wide );
	assert( !s.state.pending() && !s.state.base );
	for ( int i = 0; i < 3; i++ )
		assert( s.show( 1, 1590, 749, true ) == k_None && !s.state.pending() );
	assert( s.show( 1, 1590, 720, true ) == k_None );
}

static void test_full_screen_during_the_pending_grow()
{
	screen s;
	s.root = k_Wide;
	assert( s.show( 1, 1280, 749, false ) == k_WideTall );
	assert( s.show( 1, 1280, 749, true ) == k_Wide );
	s.configure( k_WideTall );
	assert( s.show( 1, 1280, 749, true ) == k_None );
	s.configure( k_Wide );
	assert( !s.state.pending() && !s.state.base );
	assert( s.show( 1, 1280, 749, true ) == k_None );
}

static void test_full_screen_before_the_window_covers_the_screen()
{
	screen s;
	s.root = k_Wide;
	assert( s.show( 1, 1280, 749, true ) == k_WideTall );
	s.configure( k_WideTall );
	assert( s.show( 1, 1590, 749, true ) == k_Wide );
	s.configure( k_Wide );
	assert( s.show( 1, 1590, 749, true ) == k_None && !s.state.pending() );
}

static void test_leaving_and_entering_full_screen_again()
{
	screen s;
	s.root = k_Wide;
	assert( s.show( 1, 1280, 749, false ) == k_WideTall );
	s.configure( k_WideTall );
	assert( s.show( 1, 1590, 749, true ) == k_Wide );
	s.configure( k_Wide );
	assert( s.show( 1, 1590, 720, true ) == k_None );
	assert( s.show( 1, 1280, 749, false ) == k_WideTall );
	s.configure( k_WideTall );
	assert( s.show( 1, 1590, 749, true ) == k_Wide );
	s.configure( k_Wide );
}

// 0130's case: the program asks for a full screen larger than the screen.
static void test_a_larger_full_screen_window_keeps_the_larger_screen()
{
	const screen_size_t large = { 1920, 1080 };
	screen s;
	assert( s.show( 1, 1920, 1080, true ) == large );
	s.configure( large );
	assert( s.show( 1, 1920, 1080, true ) == k_None );

	screen late;
	assert( late.show( 1, 1920, 1080, false ) == large );
	late.configure( large );
	assert( late.show( 1, 1920, 1080, true ) == k_None && late.state.base == k_Base );

	screen tall;
	assert( tall.show( 1, 1280, 800, true ) == k_Tall );
	tall.configure( k_Tall );
	assert( tall.show( 1, 1280, 800, true ) == k_None && tall.state.base == k_Base );

	screen steam_game;
	assert( steam_game.show( 1, 1280, 800, false, false ) == k_Tall );
	steam_game.configure( k_Tall );
	assert( steam_game.show( 1, 1280, 800, true, false ) == k_None && steam_game.state.base == k_Base );
}

static void test_a_larger_full_screen_after_a_tall_window_is_not_held_back()
{
	const screen_size_t large = { 1920, 1080 };
	screen s;
	assert( s.show( 1, 900, 800, false ) == k_Tall );
	s.configure( k_Tall );
	assert( s.show( 1, 1920, 1080, true ) == large );
	s.configure( large );
	assert( s.show( 1, 1920, 1080, true ) == k_None && s.state.base == k_Base );
}

static void test_full_screen_after_the_focus_was_on_a_small_window()
{
	screen s;
	s.root = k_Wide;
	assert( s.show( 1, 1280, 749, false ) == k_WideTall );
	s.configure( k_WideTall );
	assert( s.show( 2, 800, 600, false ) == k_Wide );
	s.configure( k_Wide );
	assert( s.show( 1, 1590, 749, true ) == k_None && !s.state.pending() );
}

static void test_a_tall_window_that_stays_windowed_keeps_the_larger_screen()
{
	screen s;
	s.root = k_Wide;
	assert( s.show( 1, 1280, 749, false ) == k_WideTall );
	s.configure( k_WideTall );
	for ( int i = 0; i < 3; i++ )
		assert( s.show( 1, 1590, 749, false ) == k_None && s.state.base == k_Wide );
}

int main()
{
	test_focus_returns_to_a_small_window_after_a_finished_grow();
	test_focus_change_during_a_pending_grow();
	test_focus_change_to_a_window_that_may_not_grow_during_a_pending_grow();
	test_focus_change_back_during_a_pending_restore();
	test_a_missed_notify_ends_with_the_screen_as_it_is();
	test_a_request_without_effect_does_not_block_later_fits();
	test_a_restore_without_effect_keeps_the_size_to_go_back_to();
	test_a_restore_without_effect_lets_another_window_grow_the_screen();
	test_a_second_grow_without_effect_keeps_the_size_to_go_back_to();
	test_another_screen_size_replaces_the_size_to_go_back_to();
	test_a_size_set_elsewhere_during_a_pending_grow_is_kept();
	test_another_change_of_the_screen_does_not_end_the_wait_early();
	test_a_tall_window_that_turns_full_screen_gets_the_base_size_back();
	test_full_screen_during_the_pending_grow();
	test_full_screen_before_the_window_covers_the_screen();
	test_leaving_and_entering_full_screen_again();
	test_a_larger_full_screen_window_keeps_the_larger_screen();
	test_a_larger_full_screen_after_a_tall_window_is_not_held_back();
	test_full_screen_after_the_focus_was_on_a_small_window();
	test_a_tall_window_that_stays_windowed_keeps_the_larger_screen();

	assert( screen_fit_single_axis( false, true, false ) );
	assert( screen_fit_single_axis( false, false, false ) );
	assert( screen_fit_single_axis( true, false, false ) );
	assert( !screen_fit_single_axis( true, true, false ) );
	assert( !screen_fit_single_axis( false, true, true ) );

	expect( screen_fit( 0, 0, 900, 800, 1280, 720, true ), 1280, 800, false );
	expect( screen_fit( 190, -40, 900, 800, 1280, 720, true ), 1280, 800, false );
	expect( screen_fit( 0, 0, 1500, 600, 1280, 720, true ), 1500, 720, false );
	expect( screen_fit( 0, 0, 900, 800, 1280, 720, false ), 0, 0, false );
	expect( screen_fit( 0, 0, 1366, 768, 1280, 720, false ), 1366, 768, false );
	expect( screen_fit( 8, 8, 1366, 768, 1280, 720, false ), 0, 0, false );
	expect( screen_fit( 1, 25, 1050, 666, 1280, 720, true ), 1280, 720, true );
	expect( screen_fit( 0, 0, 1280, 720, 1280, 720, false ), 1280, 720, true );
	expect( screen_fit( 0, 0, 0, 0, 1280, 720, false ), 1280, 720, true );
	expect( screen_fit( 0, 0, 900, 9000, 1280, 720, true ), 0, 0, false );

	const screen_fit_t desktop = screen_fit( 0, 0, 900, 800, 1280, 720, true );
	const screen_fit_t steam_game = screen_fit( 0, 0, 900, 800, 1280, 720, false );
	const screen_fit_t covering = screen_fit( 0, 0, 1366, 768, 1280, 720, false );
	const screen_fit_t moved = screen_fit( 8, 8, 1366, 768, 1280, 720, false );
	const screen_fit_t small = screen_fit( 0, 0, 800, 600, 1280, 720, false );
	assert( screen_fit_next( desktop, false, false ) == screen_fit_step::grow );
	assert( screen_fit_next( desktop, true, true ) == screen_fit_step::grow );
	assert( screen_fit_next( steam_game, true, false ) == screen_fit_step::restore );
	assert( screen_fit_next( steam_game, false, false ) == screen_fit_step::keep );
	assert( screen_fit_next( covering, false, false ) == screen_fit_step::grow );
	assert( screen_fit_next( covering, true, false ) == screen_fit_step::grow );
	assert( screen_fit_next( moved, true, true ) == screen_fit_step::keep );
	assert( screen_fit_next( moved, true, false ) == screen_fit_step::restore );
	assert( screen_fit_next( small, true, true ) == screen_fit_step::restore );
	assert( screen_fit_next( small, true, false ) == screen_fit_step::restore );
	assert( screen_fit_next( small, false, false ) == screen_fit_step::keep );
}
