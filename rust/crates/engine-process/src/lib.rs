//! In-memory slot state machine.
//!
//! A slot stays occupied until the current generation is confirmed dead and
//! then released. A timeout, a stale death callback, or a second release
//! cannot hand that slot to another process.

use engine_core::{EngineError, ProcessKey};

pub const SLOT_COUNT: usize = 4;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SlotState {
    Free,
    Reserved,
    Starting,
    Active,
    Stopping,
    Dead,
    Failed,
}

impl SlotState {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Free => "FREE",
            Self::Reserved => "RESERVED",
            Self::Starting => "STARTING",
            Self::Active => "ACTIVE",
            Self::Stopping => "STOPPING",
            Self::Dead => "DEAD",
            Self::Failed => "FAILED",
        }
    }

    pub fn parse(raw: &str) -> Result<Self, EngineError> {
        match raw {
            "FREE" => Ok(Self::Free),
            "RESERVED" => Ok(Self::Reserved),
            "STARTING" => Ok(Self::Starting),
            "ACTIVE" => Ok(Self::Active),
            "STOPPING" => Ok(Self::Stopping),
            "DEAD" => Ok(Self::Dead),
            "FAILED" => Ok(Self::Failed),
            _ => Err(EngineError::internal(format!("unknown slot state: {raw}"))),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Lease {
    pub slot_id: u32,
    pub generation: u64,
    pub process: ProcessKey,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SlotSnapshot {
    pub slot_id: u32,
    pub generation: u64,
    pub state: SlotState,
    pub process: Option<ProcessKey>,
    pub in_flight: bool,
    pub death_confirmed: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Slot {
    slot_id: u32,
    generation: u64,
    state: SlotState,
    process: Option<ProcessKey>,
    in_flight: bool,
    death_confirmed: bool,
}

impl Slot {
    fn free(slot_id: u32) -> Self {
        Self {
            slot_id,
            generation: 0,
            state: SlotState::Free,
            process: None,
            in_flight: false,
            death_confirmed: false,
        }
    }

    fn snapshot(&self) -> SlotSnapshot {
        SlotSnapshot {
            slot_id: self.slot_id,
            generation: self.generation,
            state: self.state,
            process: self.process.clone(),
            in_flight: self.in_flight,
            death_confirmed: self.death_confirmed,
        }
    }

    fn holds(&self, lease: &Lease) -> bool {
        self.slot_id == lease.slot_id
            && self.generation == lease.generation
            && self.process.as_ref() == Some(&lease.process)
    }
}

#[derive(Clone, Debug)]
pub struct SlotPool {
    slots: Vec<Slot>,
}

impl SlotPool {
    pub fn new(size: usize) -> Self {
        Self {
            slots: (0..size).map(|slot| Slot::free(slot as u32)).collect(),
        }
    }

    pub fn from_snapshots(rows: Vec<SlotSnapshot>) -> Result<Self, EngineError> {
        if rows.len() != SLOT_COUNT {
            return Err(EngineError::internal("slot pool row count is invalid"));
        }
        let mut slots = Vec::with_capacity(SLOT_COUNT);
        for expected in 0..SLOT_COUNT as u32 {
            let row = rows
                .iter()
                .find(|row| row.slot_id == expected)
                .ok_or_else(|| EngineError::internal("slot pool is missing a slot"))?;
            if row.state == SlotState::Free && row.process.is_some() {
                return Err(EngineError::internal("free slot has an owner"));
            }
            if row.state != SlotState::Free && row.process.is_none() {
                return Err(EngineError::internal("occupied slot has no owner"));
            }
            slots.push(Slot {
                slot_id: row.slot_id,
                generation: row.generation,
                state: row.state,
                process: row.process.clone(),
                in_flight: row.in_flight,
                death_confirmed: row.death_confirmed,
            });
        }
        Ok(Self { slots })
    }

    pub fn snapshot(&self) -> Vec<SlotSnapshot> {
        self.slots.iter().map(Slot::snapshot).collect()
    }

    pub fn free_count(&self) -> usize {
        self.slots
            .iter()
            .filter(|slot| slot.state == SlotState::Free)
            .count()
    }

    /// Startup recovery. SQLite `ACTIVE` is not proof that a process is alive.
    /// Occupied slots become unconfirmed `DEAD` and stay occupied.
    pub fn demote_unconfirmed(&mut self) -> Vec<(u32, SlotState)> {
        let mut demoted = Vec::new();
        for slot in &mut self.slots {
            if slot.state == SlotState::Free {
                continue;
            }
            let already = slot.state == SlotState::Dead && !slot.death_confirmed && !slot.in_flight;
            if already {
                continue;
            }
            let previous = slot.state;
            slot.state = SlotState::Dead;
            slot.death_confirmed = false;
            slot.in_flight = false;
            demoted.push((slot.slot_id, previous));
        }
        demoted
    }

    pub fn confirmed_running(&self) -> Vec<Lease> {
        self.slots
            .iter()
            .filter(|slot| slot.state == SlotState::Active)
            .filter_map(|slot| {
                Some(Lease {
                    slot_id: slot.slot_id,
                    generation: slot.generation,
                    process: slot.process.clone()?,
                })
            })
            .collect()
    }

    pub fn reserve(&mut self, key: ProcessKey) -> Result<Lease, EngineError> {
        if self
            .slots
            .iter()
            .any(|slot| slot.state != SlotState::Free && slot.process.as_ref() == Some(&key))
        {
            return Err(EngineError::conflict("process already holds a slot"));
        }
        let slot = self
            .slots
            .iter_mut()
            .find(|slot| slot.state == SlotState::Free && !slot.in_flight)
            .ok_or_else(|| EngineError::conflict("no free slot"))?;
        slot.generation = slot
            .generation
            .checked_add(1)
            .ok_or_else(|| EngineError::internal("slot generation overflow"))?;
        slot.state = SlotState::Reserved;
        slot.process = Some(key.clone());
        slot.in_flight = true;
        slot.death_confirmed = false;
        Ok(Lease {
            slot_id: slot.slot_id,
            generation: slot.generation,
            process: key,
        })
    }

    pub fn mark_starting(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| match slot.state {
            SlotState::Reserved if slot.in_flight => {
                slot.state = SlotState::Starting;
                Ok(true)
            }
            SlotState::Starting if slot.in_flight => Ok(true),
            _ => Err(EngineError::conflict("slot cannot enter STARTING")),
        })
    }

    pub fn on_ready(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| match slot.state {
            SlotState::Reserved | SlotState::Starting if slot.in_flight => {
                slot.state = SlotState::Active;
                slot.in_flight = false;
                Ok(true)
            }
            SlotState::Active if !slot.in_flight => Ok(true),
            _ => Err(EngineError::conflict("slot cannot enter ACTIVE")),
        })
    }

    pub fn on_failed(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| match slot.state {
            SlotState::Reserved | SlotState::Starting | SlotState::Stopping if slot.in_flight => {
                slot.state = SlotState::Failed;
                slot.in_flight = false;
                slot.death_confirmed = false;
                Ok(true)
            }
            SlotState::Failed if !slot.in_flight => Ok(true),
            _ => Err(EngineError::conflict("slot cannot enter FAILED")),
        })
    }

    pub fn begin_stop(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| match slot.state {
            SlotState::Starting if slot.in_flight => {
                slot.state = SlotState::Stopping;
                Ok(true)
            }
            SlotState::Active if !slot.in_flight => {
                slot.state = SlotState::Stopping;
                slot.in_flight = true;
                Ok(true)
            }
            SlotState::Stopping if slot.in_flight => Ok(true),
            _ => Err(EngineError::conflict("slot cannot enter STOPPING")),
        })
    }

    /// The host confirmed that no process was started for this lease.
    pub fn cancel_before_start(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| match slot.state {
            SlotState::Reserved | SlotState::Starting if slot.in_flight => {
                slot.state = SlotState::Dead;
                slot.in_flight = false;
                slot.death_confirmed = true;
                Ok(true)
            }
            _ => Err(EngineError::conflict(
                "slot already left the start sequence",
            )),
        })
    }

    /// Timeout ends the in-flight operation but does not free the slot.
    pub fn expire_in_flight(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| {
            if !slot.in_flight {
                return Ok(false);
            }
            slot.state = SlotState::Failed;
            slot.in_flight = false;
            slot.death_confirmed = false;
            Ok(true)
        })
    }

    pub fn on_died(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        self.transition(lease, |slot| {
            slot.state = SlotState::Dead;
            slot.in_flight = false;
            slot.death_confirmed = true;
            Ok(true)
        })
    }

    pub fn release(&mut self, lease: &Lease) -> Result<bool, EngineError> {
        let Some(slot) = self
            .slots
            .iter_mut()
            .find(|slot| slot.slot_id == lease.slot_id)
        else {
            return Err(EngineError::invalid("slot id is invalid"));
        };
        if !slot.holds(lease)
            || slot.state != SlotState::Dead
            || !slot.death_confirmed
            || slot.in_flight
        {
            return Ok(false);
        }
        let generation = slot.generation;
        *slot = Slot::free(lease.slot_id);
        slot.generation = generation;
        Ok(true)
    }

    fn transition(
        &mut self,
        lease: &Lease,
        apply: impl FnOnce(&mut Slot) -> Result<bool, EngineError>,
    ) -> Result<bool, EngineError> {
        let Some(slot) = self
            .slots
            .iter_mut()
            .find(|slot| slot.slot_id == lease.slot_id)
        else {
            return Err(EngineError::invalid("slot id is invalid"));
        };
        if !slot.holds(lease) {
            return Ok(false);
        }
        apply(slot)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use engine_core::{AppKey, ErrorCode, PackageId, ProcessName, SpaceId};
    use std::collections::HashSet;
    use std::sync::{Arc, Barrier, Mutex};
    use std::thread;

    fn key(space: u64, package: &str, process: &str) -> ProcessKey {
        ProcessKey {
            app: AppKey {
                space_id: SpaceId::new(space).unwrap(),
                package_name: PackageId::parse(package).unwrap(),
            },
            process_name: ProcessName::parse(process).unwrap(),
        }
    }

    fn assert_single_occupancy(pool: &SlotPool) {
        let mut seen = HashSet::new();
        for slot in pool.snapshot() {
            if slot.state == SlotState::Free {
                assert!(slot.process.is_none());
                assert!(!slot.in_flight);
                continue;
            }
            let process = slot.process.expect("occupied slot");
            assert!(
                seen.insert(process),
                "slot {} double-booked a process",
                slot.slot_id
            );
        }
    }

    #[test]
    fn stale_death_and_double_release_do_not_reuse_a_live_generation() {
        let mut pool = SlotPool::new(SLOT_COUNT);
        let first = pool.reserve(key(1, "com.example.app", "main")).unwrap();
        assert!(pool.on_ready(&first).unwrap());
        assert!(pool.on_died(&first).unwrap());
        assert!(pool.release(&first).unwrap());
        assert!(!pool.release(&first).unwrap());

        let second = pool.reserve(key(2, "com.example.app", "main")).unwrap();
        assert_ne!(first.generation, second.generation);
        assert!(!pool.on_died(&first).unwrap());
        assert!(!pool.on_ready(&first).unwrap());
        let slot = pool
            .snapshot()
            .into_iter()
            .find(|slot| slot.slot_id == second.slot_id)
            .unwrap();
        assert_eq!(slot.state, SlotState::Reserved);
        assert_eq!(slot.process.unwrap(), second.process);
        assert!(pool.on_ready(&second).unwrap());
        assert_eq!(pool.confirmed_running().len(), 1);
    }

    #[test]
    fn a_starting_slot_can_stop_but_stays_leased_until_death() {
        let mut pool = SlotPool::new(1);
        let first = pool.reserve(key(1, "com.example.one", "main")).unwrap();
        assert!(pool.mark_starting(&first).unwrap());
        assert!(pool.begin_stop(&first).unwrap());
        assert!(pool.on_ready(&first).is_err());
        assert!(!pool.release(&first).unwrap());
        assert!(pool.on_died(&first).unwrap());
        assert!(pool.release(&first).unwrap());

        let second = pool.reserve(key(2, "com.example.two", "main")).unwrap();
        assert_ne!(first.generation, second.generation);
        assert!(!pool.begin_stop(&first).unwrap());
    }

    #[test]
    fn timeout_keeps_the_slot_until_death_is_confirmed() {
        let mut pool = SlotPool::new(SLOT_COUNT);
        let stalled = pool.reserve(key(1, "com.example.one", "main")).unwrap();
        assert!(pool.expire_in_flight(&stalled).unwrap());
        let slot = pool
            .snapshot()
            .into_iter()
            .find(|slot| slot.slot_id == stalled.slot_id)
            .unwrap();
        assert_eq!(slot.state, SlotState::Failed);
        assert!(!slot.death_confirmed);
        assert!(!pool.release(&stalled).unwrap());

        let other = pool.reserve(key(1, "com.example.two", "main")).unwrap();
        assert_ne!(other.slot_id, stalled.slot_id);
        assert!(!pool.release(&stalled).unwrap());
        assert!(pool.on_died(&stalled).unwrap());
        assert!(pool.release(&stalled).unwrap());
        assert_single_occupancy(&pool);
    }

    #[test]
    fn five_parallel_reserves_fill_four_distinct_slots() {
        let pool = Arc::new(Mutex::new(SlotPool::new(SLOT_COUNT)));
        let barrier = Arc::new(Barrier::new(5));
        let mut handles = Vec::new();
        for index in 0..5 {
            let pool = pool.clone();
            let barrier = barrier.clone();
            handles.push(thread::spawn(move || {
                barrier.wait();
                let key = key(1, &format!("com.example.app{index}"), "main");
                pool.lock().unwrap().reserve(key)
            }));
        }
        let mut oks = Vec::new();
        let mut conflicts = 0;
        for handle in handles {
            match handle.join().unwrap() {
                Ok(lease) => oks.push(lease),
                Err(error) => {
                    assert_eq!(error.code, ErrorCode::Conflict);
                    conflicts += 1;
                }
            }
        }
        assert_eq!(oks.len(), 4);
        assert_eq!(conflicts, 1);
        let ids: HashSet<_> = oks.iter().map(|lease| lease.slot_id).collect();
        assert_eq!(ids.len(), 4);
        assert_single_occupancy(&pool.lock().unwrap());
    }

    #[test]
    fn thousand_reserve_release_cycles_never_double_book() {
        let pool = Arc::new(Mutex::new(SlotPool::new(SLOT_COUNT)));
        let mut handles = Vec::new();
        for thread_id in 0..8 {
            let pool = pool.clone();
            handles.push(thread::spawn(move || {
                for iteration in 0..125 {
                    let process = key(
                        1,
                        &format!("com.example.t{thread_id}"),
                        &format!("p{iteration}"),
                    );
                    let lease = loop {
                        let reserved = pool.lock().unwrap().reserve(process.clone());
                        match reserved {
                            Ok(lease) => break lease,
                            Err(error) if error.code == ErrorCode::Conflict => continue,
                            Err(error) => panic!("{}", error.message),
                        }
                    };
                    let mut guard = pool.lock().unwrap();
                    assert!(guard.mark_starting(&lease).unwrap());
                    assert!(guard.on_ready(&lease).unwrap());
                    assert!(guard.begin_stop(&lease).unwrap());
                    assert!(guard.on_died(&lease).unwrap());
                    assert!(guard.release(&lease).unwrap());
                    assert!(!guard.release(&lease).unwrap());
                    assert_single_occupancy(&guard);
                }
            }));
        }
        for handle in handles {
            handle.join().unwrap();
        }
        let guard = pool.lock().unwrap();
        assert!(guard.confirmed_running().is_empty());
        assert_eq!(guard.free_count(), SLOT_COUNT);
        assert_single_occupancy(&guard);
    }
}
