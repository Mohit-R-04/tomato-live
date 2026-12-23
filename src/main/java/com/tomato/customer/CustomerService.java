package com.tomato.customer;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Service
public class CustomerService {

    private final CustomerRepository customerRepository;

    public CustomerService(CustomerRepository customerRepository) {
        this.customerRepository = customerRepository;
    }

    @Transactional
    public Customer createProfile(UUID userId, String name, String phone) {
        Customer customer = new Customer();
        customer.setId(UUID.randomUUID());
        customer.setUserId(userId);
        customer.setName(name);
        customer.setPhone(phone);
        return customerRepository.save(customer);
    }

    @Transactional(readOnly = true)
    public Optional<Customer> findByUserId(UUID userId) {
        return customerRepository.findByUserId(userId);
    }

    @Transactional(readOnly = true)
    public boolean isOwner(UUID customerId, UUID userId) {
        return customerRepository.findById(customerId).map(c -> c.getUserId().equals(userId)).orElse(false);
    }
}
