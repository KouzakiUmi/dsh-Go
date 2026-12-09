// Plugin settings in the capabilities hub: registered client pages and
// native configuration forms supplied by the host.

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../l10n/l10n.dart';
import '../../../plugins/seams/seams.dart';
import '../../../state/plugin_config/plugin_config_state.dart';
import '../../../state/plugins_state.dart';
import '../../engine_settings/engine_settings_page.dart' show openSettingsPage, namespaceTitle;
import '../../engine_settings/schema_form.dart' show SchemaUnsupportedField;
import '../../settings/settings_widgets.dart';
import '../../theme/app_icons.dart';
import '../config/plugin_config_entries.dart';
import 'plugin_seat_page.dart';
import 'seat_links.dart';

/// The slots the hub seats, in order.
const pluginSettingsSlots = [Slots.settingsSection, Slots.generalItem];

/// The rows, for the 「插件」 group's card; watches the seats' plans. [tint]
/// is the group's hue.
List<Widget> pluginSettingsTiles(WidgetRef ref, {int tint = 0}) {
  final inventory = ref.watch(seatInventoryProvider);
  // Config may arrive before the first registration list. An older host
  // that answers without the bridge can offer its Config immediately after.
  final waitingForRegistry = ref.watch(bridgeInventoryProvider.select((s) => s.isLoading && !s.hasValue));
  final config = ref.watch(pluginConfigProvider).value;
  final bundles = ref.watch(installedPluginsProvider.select((s) => s.value));
  final overrides = ref.watch(seatOverridesProvider);
  // A package may expose its settings in several places in DSH Web. Keep
  // separate registered pages at the same level, preferring the Settings
  // entries over components that live on the plugin's bundle or row card.
  final owners = <String>{};
  final seats = <(SeatContext, SeatItem)>[];
  for (final slots in const [
    pluginSettingsSlots,
    [Slots.bundleConfig],
    [Slots.rowConfig],
  ]) {
    for (final slot in slots) {
      seats.addAll(
        _items(ref, slot).where((entry) {
          final o = entry.$2.occupant;
          return !owners.contains(o.package) && (inventory?.reports(o) ?? false);
        }),
      );
    }
    owners.addAll(seats.map((entry) => entry.$2.occupant.package));
    // A cached web registration can be unreachable on this transport. Let a
    // lower-priority native form show, while respecting explicit UI overrides.
    for (final slot in slots) {
      for (final o in inventory?.occupancy?[slot] ?? const <SlotOccupant>[]) {
        if (overrides.lookup(slot, o.package) != null) owners.add(o.package);
      }
    }
  }
  final forms = [
    if (!waitingForRegistry)
      for (final ns in pluginConfigEntries(config))
        if (pluginConfigBundle(ns, bundles, state: config) case final bundle? when !bundle.official)
          if (!owners.contains(bundle.name) &&
              !owners.contains(config?.entries[ns]?.package) &&
              overrides.lookup(Slots.settingsSection, bundle.name) == null)
            ns,
  ];
  return [
    for (final (seat, item) in seats)
      PluginSettingsTile(
        key: ValueKey([item.occupant.slot, item.occupant.package, item.occupant.cell, ?item.configNamespace].join('|')),
        seat: seat,
        item: item,
        tint: tint,
      ),
    for (final ns in forms)
      Builder(
        key: ValueKey('plugin-config:$ns'),
        builder: (context) {
          final title = pluginConfigTitle(ns, bundles, state: config, l10n: context.l10n);
          final label = context.l10n.stateConfigLabel;
          final note = pluginConfigReadOnlyNote(config, ns, l10n: context.l10n);
          return SettingsTile(
            icon: AppIcons.configure,
            tint: tint,
            title: title,
            subtitle: note == null ? label : context.l10n.pluginConfigEntryTitle(label, note),
            onTap: () => unawaited(openSettingsPage(context, ns, title: title)),
          );
        },
      ),
  ];
}

Iterable<(SeatContext, SeatItem)> _items(WidgetRef ref, String slot) {
  final plan = ref.watch(seatPlanProvider(SeatRequest(slot: slot, placement: SeatPlacement.row)));
  return [for (final item in plan.visible) (plan.seat, item)];
}

/// One plugin section as a hub row: its settings form, its island page, or
/// 「网页版」 when it only opens there.
class PluginSettingsTile extends ConsumerWidget {
  const PluginSettingsTile({super.key, required this.seat, required this.item, this.tint = 0});

  final SeatContext seat;
  final SeatItem item;
  final int tint;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final l10n = context.l10n;
    final o = item.occupant;
    final bundle = seatBundleOf(ref.watch(installedPluginsProvider.select((s) => s.value)), o.package);
    if (item.configNamespace case final ns?) {
      final title =
          bundle?.rows.where((row) => row.rowId == ns).firstOrNull?.meta?.title?.resolve() ?? namespaceTitle(ns);
      return SchemaUnsupportedField(title: title, ns: ns);
    }
    final title = seatEntryTitle(o, inventory: ref.watch(seatInventoryProvider), bundle: bundle);
    final bool web;
    final void Function(BuildContext context) open;
    if (item.mode == SeatMode.native) {
      // One settings namespace opens the same page the plugin's detail does.
      final info = ref.watch(seatInventoryProvider)?.infoOf(o.package);
      final namespaces = item.adapter is SchemaConfigAdapter && info != null
          ? SchemaConfigAdapter.namespacesFor(o, info)
          : const <String>[];
      web = false;
      open = namespaces.length == 1
          ? (context) => unawaited(openSettingsPage(context, namespaces.single, title: title))
          : (context) => unawaited(
              Navigator.of(context).push(
                PluginSeatPage.route(
                  title: title,
                  request: SeatRequest(slot: o.slot, placement: SeatPlacement.page, package: o.package, cell: o.cell),
                ),
              ),
            );
    } else {
      final entry = seatRowEntry(ref, seat, item, title: title);
      web = entry.web;
      open = entry.open;
    }
    return SettingsTile(
      icon: AppIcons.plugin,
      tint: tint,
      title: title,
      value: web ? Text(l10n.commonWeb) : null,
      onTap: () => open(context),
    );
  }
}
