package sample.event.service;

import java.time.LocalDate;
import java.util.List;
import sample.event.domain.Event;
import sample.event.repository.EventRepository;

/** イベントのサービス。Spring Data JDBC のリポジトリを呼ぶ */
public class EventService {

    private final EventRepository eventRepository;

    public EventService(EventRepository eventRepository) {
        this.eventRepository = eventRepository;
    }

    public Event find(long id) {
        return eventRepository.findById(id).orElseThrow();
    }

    public List<Event> upcoming() {
        return eventRepository.findByHeldOnAfterOrderByHeldOn(LocalDate.now());
    }

    public List<Event> unsold() {
        return eventRepository.findWithoutTickets();
    }

    public Event open(Event event) {
        return eventRepository.save(event);
    }

    public void reschedule(long id, LocalDate heldOn) {
        eventRepository.reschedule(id, heldOn);
    }

    public void cancel(long id) {
        eventRepository.deleteById(id);
    }
}
