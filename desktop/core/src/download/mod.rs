//! Downloading what a lookup found: fetching files, naming them, and keeping track of every download.

pub mod archive;
pub mod error;
pub mod http;
pub mod join;
pub mod live;
pub mod manager;
pub mod names;
pub mod pieces;
pub mod plan;
pub mod stream;
pub mod torrent;

#[cfg(test)]
pub(crate) mod testserver;
