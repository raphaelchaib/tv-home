#!/usr/bin/env bash
# Atalho para macOS: duplo clique abre o seletor de perfis do Google TV e devolve o
# launcher rápido como HOME no fim. Mesmo fluxo de tools/profiles.sh.
cd "$(dirname "$0")/.." || exit 1
./tools/profiles.sh
printf '\nPressione Enter para fechar…'
read -r _
